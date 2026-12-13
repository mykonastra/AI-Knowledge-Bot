package io.knowledgebot;

import java.net.URI;
import java.util.Set;

import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.authorization.AuthenticatedAuthorizationManager;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationManagers;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.header.HeaderWriterFilter;
import org.springframework.util.StringUtils;

@Configuration(proxyBeanMethods = false)
class SecurityConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "kb.oauth", name = "enabled", havingValue = "true")
    ClientRegistrationRepository githubRegistration(KnowledgeSettings settings,
                                                     @Value("${server.servlet.session.cookie.secure}") boolean secureCookie) {
        URI origin = settings.publicOrigin();
        boolean https = "https".equals(origin.getScheme());
        boolean loopback = origin.getHost() != null && Set.of("localhost", "127.0.0.1").contains(origin.getHost());
        if (origin.getHost() == null || origin.getRawUserInfo() != null || origin.getRawQuery() != null
                || origin.getRawFragment() != null || !Set.of("", "/").contains(origin.getPath())
                || !(https && secureCookie || loopback && "http".equals(origin.getScheme()) && !secureCookie)) {
            throw new IllegalStateException("Set an HTTPS KB_PUBLIC_ORIGIN and enable secure cookies, or use loopback HTTP locally");
        }
        var oauth = settings.oauth();
        if (!StringUtils.hasText(oauth.clientId()) || !StringUtils.hasText(oauth.clientSecret()) || oauth.allowedIds().isEmpty()) {
            throw new IllegalStateException("GitHub OAuth requires a client ID, a client secret and at least one allowed numeric user ID");
        }
        String callback = origin.resolve("/login/oauth2/code/github").toString();
        return new InMemoryClientRegistrationRepository(CommonOAuth2Provider.GITHUB.getBuilder("github")
                .clientId(oauth.clientId())
                .clientSecret(oauth.clientSecret())
                .scope("read:user")
                .userNameAttributeName("id")
                .redirectUri(callback)
                .build());
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, WorkspaceAccess workspaceAccess,
                                           ObjectProvider<ClientRegistrationRepository> registration) throws Exception {
        http.authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/", "/index.html", "/app.css", "/app.js",
                                "/readyz", "/healthz", "/api/session").permitAll()
                        .requestMatchers("/oauth2/authorization/github", "/login/oauth2/code/github").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/workspaces/demo/documents",
                                "/api/workspaces/demo/documents/{id}/content", "/api/workspaces/demo/documents/{id}/outline").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/workspaces/demo/ask",
                                "/api/workspaces/demo/documents/{id}/find").permitAll()
                        .requestMatchers("/api/workspaces/private/**").access(privateSession(workspaceAccess))
                        .anyRequest().denyAll())
                .requestCache(AbstractHttpConfigurer::disable)
                .exceptionHandling(errors -> errors.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .logout(logout -> logout.deleteCookies("KB_SESSION")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)))
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives("default-src 'self'; object-src 'none'; "
                                + "base-uri 'none'; frame-ancestors 'none'; form-action 'self'; img-src 'self' data:"))
                        .referrerPolicy(referrer -> referrer.policy(
                                org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .withObjectPostProcessor(new ObjectPostProcessor<HeaderWriterFilter>() {
                            @Override
                            public <T extends HeaderWriterFilter> T postProcess(T filter) {
                                // Finish header writes before the first asynchronous SSE flush can commit the response.
                                filter.setShouldWriteHeadersEagerly(true);
                                return filter;
                            }
                        }));

        ClientRegistrationRepository clients = registration.getIfAvailable();
        if (clients != null) {
            var resolver = new DefaultOAuth2AuthorizationRequestResolver(clients, "/oauth2/authorization");
            resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
            var userService = new DefaultOAuth2UserService();
            http.oauth2Login(login -> login
                    .authorizedClientRepository(new HttpSessionOAuth2AuthorizedClientRepository())
                    .authorizationEndpoint(endpoint -> endpoint.authorizationRequestResolver(resolver))
                    .userInfoEndpoint(endpoint -> endpoint.userService(request -> {
                        OAuth2User user = userService.loadUser(request);
                        if (workspaceAccess.allowedId(user) == null) {
                            throw new OAuth2AuthenticationException(new OAuth2Error("account_not_allowed"));
                        }
                        return user;
                    }))
                    .defaultSuccessUrl("/?workspace=private", true)
                    .failureHandler((request, response, exception) -> response.sendRedirect("/?auth=failed")));
        }
        return http.build();
    }

    private AuthorizationManager<RequestAuthorizationContext> privateSession(WorkspaceAccess access) {
        return AuthorizationManagers.allOf(AuthenticatedAuthorizationManager.authenticated(), (authentication, context) -> {
            // A tab can still hold another account's UI state after the session cookie changes.
            String expected = context.getRequest().getHeader("X-KB-Account");
            if (expected == null) {
                return new AuthorizationDecision(true);
            }
            Long actual = access.userId(authentication.get());
            return new AuthorizationDecision(actual != null && expected.equals(actual.toString()));
        });
    }
}
