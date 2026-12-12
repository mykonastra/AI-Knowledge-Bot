package io.knowledgebot;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Component;

@Component
final class WorkspaceAccess {
    private final KnowledgeSettings settings;

    WorkspaceAccess(KnowledgeSettings settings) {
        this.settings = settings;
    }

    String workspace(String selection, Authentication authentication) {
        if ("demo".equals(selection) && settings.demoEnabled()) {
            return "demo";
        }
        if ("private".equals(selection)) {
            Long id = userId(authentication);
            if (id == null) {
                throw new ApiProblem(HttpStatus.FORBIDDEN, "需要有权限的 GitHub 账号才能访问私有空间。");
            }
            return "github-" + id;
        }
        throw new ApiProblem(HttpStatus.NOT_FOUND, "知识空间未开放。");
    }

    Long userId(Authentication authentication) {
        if (!(authentication instanceof OAuth2AuthenticationToken oauth)
                || !oauth.isAuthenticated() || !"github".equals(oauth.getAuthorizedClientRegistrationId())) {
            return null;
        }
        return allowedId(oauth.getPrincipal());
    }

    Long allowedId(OAuth2User user) {
        Object id = user.getAttribute("id");
        if (settings.oauth().enabled() && id instanceof Number numeric
                && settings.oauth().allowedIds().contains(numeric.longValue())) {
            return numeric.longValue();
        }
        return null;
    }
}
