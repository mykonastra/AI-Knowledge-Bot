package io.knowledgebot;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Login;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(KnowledgeController.class)
@Import({SecurityConfiguration.class, WorkspaceAccess.class})
@EnableConfigurationProperties(KnowledgeSettings.class)
@TestPropertySource(properties = {"kb.oauth.enabled=true", "kb.oauth.client-id=testing-client", "kb.oauth.client-secret=testing-only",
        "kb.oauth.allowed-ids=101,202"})
class WorkspaceSecurityTest {
    @Autowired private MockMvc mvc;
    @Autowired private ClientRegistrationRepository clients;
    @MockitoBean private DocumentLibrary library;
    @MockitoBean private Answers answers;
    @MockitoBean private ChromaStore chroma;
    @MockitoBean private ApplicationAvailability availability;

    @Test
    void guestCanReadDemoButNotPrivateFiles() throws Exception {
        when(library.list("demo")).thenReturn(List.of());
        mvc.perform(get("/api/workspaces/demo/documents")).andExpect(status().isOk());
        mvc.perform(get("/api/workspaces/private/documents")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/session")).andExpect(status().isOk()).andExpect(jsonPath("$.csrfToken").isNotEmpty())
                .andExpect(jsonPath("$.privateAccess").value(false));
    }

    @Test
    void guestReadinessDependsOnApplicationAndIndex() throws Exception {
        when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);
        mvc.perform(get("/readyz")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.indexReady").value(false));
        verifyNoInteractions(chroma);

        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        when(chroma.healthy()).thenReturn(false, true);
        mvc.perform(get("/readyz")).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.indexReady").value(false));
        mvc.perform(get("/readyz")).andExpect(status().isOk())
                .andExpect(jsonPath("$.indexReady").value(true));
        verifyNoInteractions(library);
    }

    @Test
    void healthSharesDependencyReadsButReadinessStillChecksTheIndexDirectly() throws Exception {
        when(library.demoReady()).thenReturn(true);
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        when(chroma.healthy()).thenReturn(false, true);

        var first = mvc.perform(get("/healthz")).andExpect(request().asyncStarted()).andReturn();
        var second = mvc.perform(get("/healthz")).andExpect(request().asyncStarted()).andReturn();
        for (var probe : List.of(first, second)) {
            mvc.perform(asyncDispatch(probe)).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.indexReady").value(false)).andExpect(jsonPath("$.demoReady").value(true));
        }
        verify(chroma).healthy();

        mvc.perform(get("/readyz")).andExpect(status().isOk()).andExpect(jsonPath("$.indexReady").value(true));
        verify(chroma, times(2)).healthy();
    }

    @Test
    void ownerIsDerivedFromGitHubIdRatherThanLoginOrRequestData() throws Exception {
        when(library.list("github-101")).thenReturn(List.of(new ChromaStore.IndexedDocument("one", "内部手册.md", 2, 10, "now")));
        when(library.list("github-202")).thenReturn(List.of());
        mvc.perform(get("/api/workspaces/private/documents?owner=202").with(github(101)))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].title").value("内部手册.md"));
        mvc.perform(get("/api/workspaces/private/documents?owner=101").with(github(202)))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get("/api/workspaces/private/documents").with(github(303))).andExpect(status().isForbidden());
    }

    @Test
    void aPrivateRequestFromATabWithAnotherAccountIsRejectedBeforeItReadsOrWrites() throws Exception {
        String path = "/api/workspaces/private/documents";
        var file = new MockMultipartFile("file", "notes.txt", "text/plain", new byte[]{65});
        mvc.perform(get("/api/session").with(github(202))).andExpect(status().isOk())
                .andExpect(jsonPath("$.accountId").value("202"));
        mvc.perform(get(path).header("X-KB-Account", "101").with(github(202))).andExpect(status().isForbidden());
        mvc.perform(multipart(path).file(file).header("X-KB-Account", "101").with(github(202)).with(csrf()))
                .andExpect(status().isForbidden());
        verifyNoInteractions(library);
        mvc.perform(get(path).header("X-KB-Account", "202").with(github(202))).andExpect(status().isOk());
        verify(library).list("github-202");
    }

    @Test
    void documentListRevalidationChecksTheAccountAndCurrentContents() throws Exception {
        String path = "/api/workspaces/private/documents";
        when(library.list("github-101")).thenReturn(List.of());
        when(library.list("github-202")).thenReturn(List.of());
        String tag = mvc.perform(get(path).with(github(101)))
                .andExpect(status().isOk())
                .andExpect(header().exists(HttpHeaders.ETAG))
                .andReturn().getResponse().getHeader(HttpHeaders.ETAG);

        mvc.perform(get(path).with(github(101)).header(HttpHeaders.IF_NONE_MATCH, tag))
                .andExpect(status().isNotModified()).andExpect(content().string(""))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
        mvc.perform(get(path).with(github(202)).header(HttpHeaders.IF_NONE_MATCH, tag))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.ETAG, not(tag)));
        mvc.perform(get(path).header(HttpHeaders.IF_NONE_MATCH, tag))
                .andExpect(status().isUnauthorized()).andExpect(header().doesNotExist(HttpHeaders.ETAG));
        mvc.perform(get(path).with(github(303)).header(HttpHeaders.IF_NONE_MATCH, tag))
                .andExpect(status().isForbidden()).andExpect(header().doesNotExist(HttpHeaders.ETAG));

        when(library.list("github-101")).thenReturn(List.of(
                new ChromaStore.IndexedDocument("one", "新规程.md", 2, 10, "now")));
        mvc.perform(get(path).with(github(101)).header(HttpHeaders.IF_NONE_MATCH, tag))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.ETAG, not(tag)))
                .andExpect(jsonPath("$[0].title").value("新规程.md"));
    }

    @Test
    void privateLibraryHasAnOwnerSpecificValidatorThatCoversTheArchive() throws Exception {
        String path = "/api/workspaces/private/library";
        var current = new ChromaStore.IndexedDocument("active", "在用.md", 1, 20, "now");
        var old = new ChromaStore.IndexedDocument("archived", "归档.md", 1, 20, "then");
        var before = new DocumentLibrary.Inventory(List.of(current), List.of(old), 30);
        when(library.inventory("github-101")).thenReturn(before);
        when(library.inventory("github-202")).thenReturn(new DocumentLibrary.Inventory(List.of(), List.of(), 30));

        String tag = mvc.perform(get(path).with(github(101)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.active[0].id").value("active"))
                .andExpect(jsonPath("$.archived[0].id").value("archived")).andExpect(jsonPath("$.limit").value(30))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                .andReturn().getResponse().getHeader(HttpHeaders.ETAG);
        mvc.perform(get(path).with(github(101)).header(HttpHeaders.IF_NONE_MATCH, tag)).andExpect(status().isNotModified());
        mvc.perform(get(path).with(github(202)).header(HttpHeaders.IF_NONE_MATCH, tag))
                .andExpect(status().isOk()).andExpect(jsonPath("$.archived").isEmpty())
                .andExpect(header().string(HttpHeaders.ETAG, not(tag)));
        mvc.perform(get(path).header(HttpHeaders.IF_NONE_MATCH, tag)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).with(github(202)).header("X-KB-Account", "101")).andExpect(status().isForbidden());

        when(library.inventory("github-101")).thenReturn(new DocumentLibrary.Inventory(List.of(current), List.of(), 30));
        mvc.perform(get(path).with(github(101)).header(HttpHeaders.IF_NONE_MATCH, tag))
                .andExpect(status().isOk()).andExpect(jsonPath("$.archived").isEmpty())
                .andExpect(header().string(HttpHeaders.ETAG, not(tag)));
    }

    @Test
    void contentsHaveTheSameWorkspaceBoundaryAsDocumentListings() throws Exception {
        String id = "a".repeat(64);
        var content = new ChromaStore.DocumentContent(
                new ChromaStore.IndexedDocument(id, "内部手册.md", 1, 25, "now"),
                List.of(new DocumentParser.Passage("仅账号可读", "交接", 0, 1)));
        when(library.content("github-101", id)).thenReturn(content);
        when(library.content("github-202", id)).thenThrow(new ApiProblem(HttpStatus.NOT_FOUND, "当前空间中找不到此文档。"));
        when(library.content("demo", id)).thenThrow(new ApiProblem(HttpStatus.NOT_FOUND, "当前空间中找不到此文档。"));
        when(library.contentPage("github-101", id, 1)).thenReturn(content);
        when(library.contentPage("github-202", id, 1)).thenThrow(new ApiProblem(HttpStatus.NOT_FOUND, "当前文档中找不到此片段。"));
        mvc.perform(get("/api/workspaces/private/documents/{id}/content", id)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/workspaces/private/documents/{id}/content?owner=202", id).with(github(101)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.passages[0].text").value("仅账号可读"))
                .andExpect(header().string("Cache-Control", containsString("no-store")));
        mvc.perform(get("/api/workspaces/private/documents/{id}/content?owner=101", id).with(github(202)))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/workspaces/demo/documents/{id}/content", id)).andExpect(status().isNotFound());
        mvc.perform(get("/api/workspaces/demo/documents/{id}/content", "invalid")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/workspaces/private/documents/{id}/content?part=1", id).with(github(101)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.passages[0].part").value(1));
        mvc.perform(get("/api/workspaces/private/documents/{id}/content?part=1", id).with(github(202)))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/workspaces/private/documents/{id}/content?part=0", id).with(github(101)))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/workspaces/private/documents/{id}/content?part=181", id).with(github(101)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void deletionAndUploadRequireCsrfAndHavePrivateScope() throws Exception {
        String id = "a".repeat(64);
        var file = new MockMultipartFile("file", "notes.txt", "text/plain", new byte[]{65});
        mvc.perform(delete("/api/workspaces/private/documents/{id}", id).with(github(101))).andExpect(status().isForbidden());
        mvc.perform(multipart("/api/workspaces/private/documents").file(file).with(github(101))).andExpect(status().isForbidden());
        mvc.perform(multipart("/api/workspaces/demo/documents").file(file).with(github(101)).with(csrf())).andExpect(status().isForbidden());
        verify(library, never()).add(anyString(), anyString(), any(byte[].class));
        verify(library, never()).remove(anyString(), anyString());
        mvc.perform(delete("/api/workspaces/private/documents/{id}", id).with(github(101)).with(csrf())).andExpect(status().isNoContent());
        verify(library).remove("github-101", id);
    }

    @Test
    void archivingAndRestoringRequireCsrfAndUseTheAuthenticatedAccount() throws Exception {
        String id = "a".repeat(64);
        String path = "/api/workspaces/private/documents/{id}/archive";
        mvc.perform(put(path, id).with(github(101))).andExpect(status().isForbidden());
        mvc.perform(delete(path, id).with(github(101))).andExpect(status().isForbidden());
        mvc.perform(put(path, id).with(csrf()).with(github(303))).andExpect(status().isForbidden());
        verifyNoInteractions(library);

        mvc.perform(put(path + "?owner=202", id).with(csrf()).with(github(101)))
                .andExpect(status().isNoContent());
        mvc.perform(delete(path + "?owner=101", id).with(csrf()).with(github(202)))
                .andExpect(status().isNoContent());
        verify(library).setArchived("github-101", id, true);
        verify(library).setArchived("github-202", id, false);
        mvc.perform(get("/api/workspaces/private/documents/archived")).andExpect(status().isUnauthorized());
    }

    @Test
    void archivedUploadAndReplacementRequireCsrfAndUseTheAuthenticatedAccount() throws Exception {
        String id = "a".repeat(64);
        String candidate = "b".repeat(64);
        var file = new MockMultipartFile("file", "notes.txt", "text/plain", new byte[]{65});
        String upload = "/api/workspaces/private/documents/archived";
        String replace = "/api/workspaces/private/documents/{id}/replacement/{archivedId}";
        mvc.perform(multipart(upload).file(file).with(github(101))).andExpect(status().isForbidden());
        mvc.perform(put(replace, id, candidate).with(github(101))).andExpect(status().isForbidden());
        mvc.perform(put(replace, id, "invalid").with(csrf()).with(github(101))).andExpect(status().isBadRequest());
        mvc.perform(put(replace, id, candidate).with(csrf()).with(github(303))).andExpect(status().isForbidden());
        verifyNoInteractions(library);

        mvc.perform(multipart(upload + "?owner=202").file(file).with(csrf()).with(github(101)))
                .andExpect(status().isOk());
        mvc.perform(put(replace + "?owner=101", id, candidate).with(csrf()).with(github(202)))
                .andExpect(status().isNoContent());
        verify(library).addArchived(eq("github-101"), eq("notes.txt"), any(byte[].class));
        verify(library).replaceVersion("github-202", id, candidate);
    }

    @Test
    void reextractingAnArchivedWordUploadRequiresTheUsersSessionAndCsrf() throws Exception {
        String path = "/api/workspaces/private/documents/archived";
        var file = new MockMultipartFile("file", "notes.docx", "application/octet-stream", new byte[]{65});
        mvc.perform(multipart(path).file(file).param("reextract", "true").with(github(101)))
                .andExpect(status().isForbidden());
        mvc.perform(multipart(path).file(file).param("reextract", "true").with(csrf()))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(library);

        mvc.perform(multipart(path).file(file).param("reextract", "true").param("owner", "202")
                        .with(csrf()).with(github(101)))
                .andExpect(status().isOk());
        verify(library).reextractArchived(eq("github-101"), eq("notes.docx"), any(byte[].class));
    }

    @Test
    void readerToolsUseTheAuthenticatedScopeAndProtectPrivateSearchWithCsrf() throws Exception {
        String id = "a".repeat(64);
        String archived = "/api/workspaces/private/documents/archived/{id}";
        String demo = "/api/workspaces/demo/documents/{id}";
        String query = "{\"phrase\":\" RLS-270 \"}";
        mvc.perform(get(archived + "/outline", id)).andExpect(status().isUnauthorized());
        mvc.perform(post(archived + "/find", id).with(github(101)).contentType(MediaType.APPLICATION_JSON).content(query))
                .andExpect(status().isForbidden());
        mvc.perform(post(archived + "/find", id).with(github(101)).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phrase\":\"\"}")).andExpect(status().isBadRequest());
        verifyNoInteractions(library);

        mvc.perform(get(archived + "/outline?owner=202", id).with(github(101))).andExpect(status().isOk());
        mvc.perform(post(archived + "/find?owner=101", id).with(github(202)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(query)).andExpect(status().isOk());
        mvc.perform(get(demo + "/outline", id)).andExpect(status().isOk());
        mvc.perform(post(demo + "/find", id).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(query))
                .andExpect(status().isOk());
        verify(library).outline("github-101", id, true);
        verify(library).findInDocument("github-202", id, true, "RLS-270");
        verify(library).outline("demo", id, false);
        verify(library).findInDocument("demo", id, false, "RLS-270");
    }

    @Test
    void oauthRedirectUsesFixedCallbackStateAndPkce() throws Exception {
        mvc.perform(get("/oauth2/authorization/github").header("X-Forwarded-Host", "other.example"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", allOf(containsString("https://github.com/login/oauth/authorize?"),
                        containsString("state="), containsString("code_challenge="), containsString("code_challenge_method=S256"),
                        containsString("redirect_uri=http://localhost:8080/login/oauth2/code/github"))));
    }

    @Test
    void validatesQuestionsBeforeSearch() throws Exception {
        mvc.perform(post("/api/workspaces/demo/ask").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\" \"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(answers);
    }

    @Test
    void multiDocumentRequestsUseTheAuthenticatedWorkspaceAndPreserveLegacySingleSelection() throws Exception {
        String first = "a".repeat(64);
        String second = "b".repeat(64);
        String selection = """
                {"question":" 有哪些规定？ ", "documentIds":["%s","%s","%s"], "mode":"search"}
                """.formatted(first, second, first);
        mvc.perform(post("/api/workspaces/private/ask").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(selection)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/workspaces/private/ask?owner=202").with(github(101)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON).content(selection)).andExpect(status().isOk());
        verify(answers).stream("github-101",
                new Answers.Request("有哪些规定？", List.of(first, second), Answers.Mode.SEARCH, null, List.of(), true));
        mvc.perform(post("/api/workspaces/private/ask?owner=101").with(github(202)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"P1\",\"documentIds\":[\"" + first + "\"],\"mode\":\"exact\"}"))
                .andExpect(status().isOk());
        verify(answers).stream("github-202",
                new Answers.Request("P1", List.of(first), Answers.Mode.EXACT, null, List.of(), true));
        mvc.perform(post("/api/workspaces/demo/ask").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"几点？\",\"documentId\":\"" + first + "\"}")).andExpect(status().isOk());
        verify(answers).stream("demo",
                new Answers.Request("几点？", List.of(first), Answers.Mode.ANSWER, null, List.of(), true));
    }

    @Test
    void followupAndDraftPreferenceAreForwardedWithinTheAuthenticatedScope() throws Exception {
        String id = "a".repeat(64);
        mvc.perform(post("/api/workspaces/private/ask?owner=202").with(github(101)).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"question":" 那多久同步？ ","documentIds":["%s"],
                                 "previousQuestions":[" P1 多久确认？ "],"streamDraft":false}
                                """.formatted(id)))
                .andExpect(status().isOk());
        verify(answers).stream("github-101", new Answers.Request("那多久同步？", List.of(id),
                Answers.Mode.ANSWER, null, List.of("P1 多久确认？"), false));
    }

    @Test
    void rejectsAmbiguousOrMalformedSelectionsBeforeQuerying() throws Exception {
        String id = "a".repeat(64);
        var invalid = List.of(
                "\"documentId\":\"%s\",\"documentIds\":[\"%s\"]".formatted(id, id),
                "\"documentIds\":[null]",
                "\"documentIds\":[\"invalid\"]",
                "\"documentIds\":[" + ("\"" + id + "\",").repeat(30) + "\"" + id + "\"]",
                "\"mode\":\"unknown\"",
                "\"mode\":\"exact\",\"cursor\":\"invalid\"",
                "\"mode\":\"search\",\"cursor\":\"4." + id + "\"",
                "\"previousQuestions\":[null]",
                "\"previousQuestions\":[\" \"]",
                "\"previousQuestions\":[\"one\",\"two\",\"three\"]",
                "\"previousQuestions\":[\"" + "a".repeat(501) + "\"]",
                "\"mode\":\"exact\",\"previousQuestions\":[\"P1 的时限？\"]");
        for (String arguments : invalid) {
            mvc.perform(post("/api/workspaces/demo/ask").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"几点？\"," + arguments + "}"))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(answers);
    }

    private RequestPostProcessor github(long id) {
        return oauth2Login().clientRegistration(clients.findByRegistrationId("github"))
                .attributes(attributes -> { attributes.put("id", id); attributes.put("login", "same-display-name"); });
    }
}
