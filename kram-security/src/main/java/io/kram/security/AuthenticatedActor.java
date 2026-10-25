package io.kram.security;

import io.kram.engine.domain.Actor;
import java.util.Set;

public record AuthenticatedActor(Actor actor, Set<String> scopes, String tokenId) {
    public AuthenticatedActor { scopes = Set.copyOf(scopes); }
    public void require(String scope) { if (!scopes.contains(scope) && !scopes.contains("kram:admin")) throw new AccessDeniedException(); }
}
