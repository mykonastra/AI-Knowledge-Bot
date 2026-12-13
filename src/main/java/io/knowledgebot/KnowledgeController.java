package io.knowledgebot;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@RestController
final class KnowledgeController {
    private static final String DOCUMENT_PATH = "/api/workspaces/{scope}/documents";
    private static final String PRIVATE_DOCUMENT_PATH = "/api/workspaces/private/documents";
    private static final String DOCUMENT_ID = "[a-f0-9]{64}";
    private final KnowledgeSettings settings;
    private final WorkspaceAccess access;
    private final DocumentLibrary library;
    private final Answers answers;
    private final ChromaStore chroma;
    private final ObjectMapper json;
    private final RestClient ollama;
    private final String chatModel;
    private final String embeddingModel;
    private final ApplicationAvailability availability;
    private final Mono<DependencyStatus> dependencyStatus;

    KnowledgeController(KnowledgeSettings settings, WorkspaceAccess access, DocumentLibrary library, Answers answers,
                        ChromaStore chroma, ApplicationAvailability availability, ObjectMapper json,
                        @Value("${spring.ai.ollama.base-url}") String ollamaBase,
                        @Value("${spring.ai.ollama.chat.model}") String chatModel,
                        @Value("${spring.ai.ollama.embedding.model}") String embeddingModel) {
        this.settings = settings;
        this.access = access;
        this.library = library;
        this.answers = answers;
        this.chroma = chroma;
        this.json = json;
        this.chatModel = chatModel;
        this.embeddingModel = embeddingModel;
        this.availability = availability;
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        requests.setReadTimeout(Duration.ofSeconds(3));
        ollama = RestClient.builder().requestFactory(requests).baseUrl(ollamaBase).build();
        dependencyStatus = Mono.fromSupplier(() -> {
            boolean indexed = indexAvailable();
            return new DependencyStatus(indexed, indexed && modelsAvailable());
        }).subscribeOn(Schedulers.boundedElastic()).cache(Duration.ofSeconds(2));
    }

    record Session(boolean demoEnabled, boolean githubLogin, boolean privateAccess, String username, String accountId, String model,
                   String csrfHeader, String csrfToken) {}

    record DocumentSearch(@NotBlank @Size(max = 500) String phrase) {}
    private record DependencyStatus(boolean indexReady, boolean modelsReady) {}

    record Question(@NotBlank @Size(max = 500) String question,
                    @Pattern(regexp = DOCUMENT_ID) String documentId,
                    @Size(max = DocumentLibrary.DOCUMENT_LIMIT) List<@NotNull @Pattern(regexp = DOCUMENT_ID) String> documentIds,
                    @Pattern(regexp = "answer|search|exact") String mode,
                    @Pattern(regexp = Answers.CURSOR_FORMAT) String cursor,
                    @Size(max = 2) List<@NotBlank @Size(max = 500) String> previousQuestions,
                    Boolean streamDraft) {
        Answers.Mode selectedMode() {
            return mode == null ? Answers.Mode.ANSWER : Answers.Mode.valueOf(mode.toUpperCase(Locale.ROOT));
        }

        List<String> selectedDocuments() {
            if (documentId != null) {
                if (documentIds != null && !documentIds.isEmpty()) {
                    throw new ApiProblem(HttpStatus.BAD_REQUEST, "documentId 与 documentIds 只能指定其中一项。");
                }
                return List.of(documentId);
            }
            return documentIds == null ? List.of() : documentIds.stream().distinct().toList();
        }

        List<String> history() {
            return previousQuestions == null ? List.of() : previousQuestions.stream().map(String::strip).toList();
        }
    }

    @GetMapping("/api/session")
    Session session(Authentication authentication, CsrfToken csrf) {
        Long id = access.userId(authentication);
        boolean privateAccess = id != null;
        String username = privateAccess ? ((OAuth2AuthenticationToken) authentication).getPrincipal().getAttribute("login") : null;
        boolean canAsk = settings.demoEnabled() || privateAccess;
        return new Session(settings.demoEnabled(), settings.oauth().enabled(), privateAccess, username,
                id == null ? null : id.toString(), chatModel,
                canAsk ? csrf.getHeaderName() : null, canAsk ? csrf.getToken() : null);
    }

    @GetMapping(DOCUMENT_PATH)
    ResponseEntity<List<ChromaStore.IndexedDocument>> documents(@PathVariable String scope, Authentication authentication) {
        String workspace = access.workspace(scope, authentication);
        return documentListing(workspace, library.list(workspace));
    }

    @GetMapping("/api/workspaces/private/library")
    ResponseEntity<DocumentLibrary.Inventory> privateLibrary(Authentication authentication) {
        String workspace = access.workspace("private", authentication);
        return documentListing(workspace, library.inventory(workspace));
    }

    private <T> ResponseEntity<T> documentListing(String workspace, T listing) {
        String version = ChromaStore.sha256(json.writeValueAsBytes(List.of(workspace, listing)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).eTag(version).body(listing);
    }

    @GetMapping(DOCUMENT_PATH + "/{id}/content")
    ChromaStore.DocumentContent content(@PathVariable String scope, @PathVariable @Pattern(regexp = DOCUMENT_ID) String id,
                                        @RequestParam(required = false) @Min(1) @Max(DocumentParser.MAX_CHUNKS) Integer part,
                                        Authentication authentication) {
        String workspace = access.workspace(scope, authentication);
        return part == null ? library.content(workspace, id) : library.contentPage(workspace, id, part);
    }

    @GetMapping(DOCUMENT_PATH + "/{id}/outline")
    List<ChromaStore.PassagePosition> outline(@PathVariable String scope, @PathVariable @Pattern(regexp = DOCUMENT_ID) String id,
                                            Authentication authentication) {
        return library.outline(access.workspace(scope, authentication), id, false);
    }

    @PostMapping(path = DOCUMENT_PATH + "/{id}/find", consumes = MediaType.APPLICATION_JSON_VALUE)
    List<DocumentLibrary.PassageHit> find(@PathVariable String scope, @PathVariable @Pattern(regexp = DOCUMENT_ID) String id,
                                       @Valid @RequestBody DocumentSearch query, Authentication authentication) {
        return library.findInDocument(access.workspace(scope, authentication), id, false, query.phrase().strip());
    }

    @GetMapping(PRIVATE_DOCUMENT_PATH + "/archived")
    List<ChromaStore.IndexedDocument> archived(Authentication authentication) {
        return library.archived(access.workspace("private", authentication));
    }

    @GetMapping(PRIVATE_DOCUMENT_PATH + "/archived/{id}/content")
    ChromaStore.DocumentContent archivedContent(@PathVariable @Pattern(regexp = DOCUMENT_ID) String id,
                                               @RequestParam(required = false) @Min(1) @Max(DocumentParser.MAX_CHUNKS) Integer part,
                                               Authentication authentication) {
        return library.archivedContent(access.workspace("private", authentication), id, part);
    }

    @GetMapping(PRIVATE_DOCUMENT_PATH + "/archived/{id}/outline")
    List<ChromaStore.PassagePosition> archivedOutline(@PathVariable @Pattern(regexp = DOCUMENT_ID) String id,
                                                     Authentication authentication) {
        return library.outline(access.workspace("private", authentication), id, true);
    }

    @PostMapping(path = PRIVATE_DOCUMENT_PATH + "/archived/{id}/find", consumes = MediaType.APPLICATION_JSON_VALUE)
    List<DocumentLibrary.PassageHit> findArchived(@PathVariable @Pattern(regexp = DOCUMENT_ID) String id,
                                                @Valid @RequestBody DocumentSearch query, Authentication authentication) {
        return library.findInDocument(access.workspace("private", authentication), id, true, query.phrase().strip());
    }

    @PostMapping(path = PRIVATE_DOCUMENT_PATH, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ChromaStore.IndexedDocument upload(@RequestParam("file") MultipartFile file, Authentication authentication) throws IOException {
        String workspace = access.workspace("private", authentication);
        return library.add(workspace, file.getOriginalFilename(), documentBytes(file));
    }

    @PostMapping(path = PRIVATE_DOCUMENT_PATH + "/archived", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ChromaStore.IndexedDocument uploadArchived(@RequestParam("file") MultipartFile file,
                                               @RequestParam(defaultValue = "false") boolean reextract,
                                               Authentication authentication) throws IOException {
        String workspace = access.workspace("private", authentication);
        String filename = file.getOriginalFilename();
        byte[] bytes = documentBytes(file);
        return reextract ? library.reextractArchived(workspace, filename, bytes) : library.addArchived(workspace, filename, bytes);
    }

    private byte[] documentBytes(MultipartFile file) throws IOException {
        if (file.isEmpty()) {
            throw new ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "请选择包含文本的文件。");
        }
        return file.getBytes();
    }

    @DeleteMapping(PRIVATE_DOCUMENT_PATH + "/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void delete(@PathVariable @Pattern(regexp = DOCUMENT_ID) String id, Authentication authentication) {
        library.remove(access.workspace("private", authentication), id);
    }

    @PutMapping(PRIVATE_DOCUMENT_PATH + "/{id}/archive")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void archive(@PathVariable @Pattern(regexp = DOCUMENT_ID) String id, Authentication authentication) {
        library.setArchived(access.workspace("private", authentication), id, true);
    }

    @DeleteMapping(PRIVATE_DOCUMENT_PATH + "/{id}/archive")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void restore(@PathVariable @Pattern(regexp = DOCUMENT_ID) String id, Authentication authentication) {
        library.setArchived(access.workspace("private", authentication), id, false);
    }

    @PutMapping(PRIVATE_DOCUMENT_PATH + "/{id}/replacement/{archivedId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void replace(@PathVariable @Pattern(regexp = DOCUMENT_ID) String id,
                 @PathVariable @Pattern(regexp = DOCUMENT_ID) String archivedId, Authentication authentication) {
        library.replaceVersion(access.workspace("private", authentication), id, archivedId);
    }

    @PostMapping(path = "/api/workspaces/{scope}/ask", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<Flux<ServerSentEvent<Object>>> ask(@PathVariable String scope, @Valid @RequestBody Question question,
                                                      Authentication authentication) {
        String workspace = access.workspace(scope, authentication);
        Answers.Mode mode = question.selectedMode();
        if (question.cursor() != null && mode != Answers.Mode.EXACT) {
            throw new ApiProblem(HttpStatus.BAD_REQUEST, "只有精确查找支持翻页。");
        }
        var history = question.history();
        if (!history.isEmpty() && mode != Answers.Mode.ANSWER) {
            throw new ApiProblem(HttpStatus.BAD_REQUEST, "只有问答支持接续前文。");
        }
        var request = new Answers.Request(question.question().strip(), question.selectedDocuments(), mode,
                question.cursor(), history, !Boolean.FALSE.equals(question.streamDraft()));
        return ResponseEntity.ok().header("X-Accel-Buffering", "no")
                .body(answers.stream(workspace, request));
    }

    @GetMapping("/readyz")
    ResponseEntity<Map<String, Object>> readiness() {
        boolean ready = indexReady();
        return ResponseEntity.status(ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("status", ready ? "up" : "unavailable", "indexReady", ready));
    }

    @GetMapping("/healthz")
    Mono<ResponseEntity<Map<String, Object>>> health() {
        if (!acceptingTraffic()) return Mono.just(healthResponse(false, false));
        return dependencyStatus.map(sample -> {
            boolean indexReady = acceptingTraffic() && sample.indexReady();
            return healthResponse(indexReady, indexReady && sample.modelsReady());
        });
    }

    private ResponseEntity<Map<String, Object>> healthResponse(boolean indexReady, boolean modelsReady) {
        boolean demoReady = library.demoReady();
        boolean ready = indexReady && modelsReady && demoReady;
        return ResponseEntity.status(ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("status", ready ? "up" : "unavailable", "indexReady", indexReady,
                        "modelsReady", modelsReady, "demoReady", demoReady));
    }

    private boolean indexReady() {
        return acceptingTraffic() && indexAvailable();
    }

    private boolean acceptingTraffic() {
        return availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
    }

    private boolean indexAvailable() {
        try {
            return chroma.healthy();
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private boolean modelsAvailable() {
        try {
            JsonNode tags = ollama.get().uri("/api/tags").retrieve().body(JsonNode.class);
            var availableModels = new HashSet<String>();
            if (tags != null) {
                tags.path("models").forEach(model -> availableModels.add(model.path("name").asText()));
            }
            return modelAvailable(availableModels, chatModel) && modelAvailable(availableModels, embeddingModel);
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private boolean modelAvailable(HashSet<String> availableModels, String configured) {
        String name = configured.substring(configured.lastIndexOf('/') + 1);
        return availableModels.contains(configured)
                || (!name.contains(":") && !name.contains("@") && availableModels.contains(configured + ":latest"));
    }
}
