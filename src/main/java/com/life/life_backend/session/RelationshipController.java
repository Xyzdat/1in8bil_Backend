package com.life.life_backend.session;

import com.life.life_backend.engine.adult.RelationshipInteractions;
import com.life.life_backend.identity.GuestIdentity;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping(path = "/api/v1/sessions/{sessionId}/relationships/{personId}/interactions",
        produces = MediaType.APPLICATION_JSON_VALUE)
class RelationshipController {
    private final GuestIdentity identity;
    private final SessionService sessions;

    RelationshipController(GuestIdentity identity, SessionService sessions) {
        this.identity = identity;
        this.sessions = sessions;
    }

    @GetMapping
    ResponseEntity<RelationshipInteractions.Options> options(@CookieValue(name = GuestIdentity.COOKIE_NAME, required = false) String token,
            @PathVariable UUID sessionId, @PathVariable String personId) {
        var result = sessions.relationshipOptions(identity.requireOwner(token), sessionId, personId);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<SessionView> interact(@CookieValue(name = GuestIdentity.COOKIE_NAME, required = false) String token,
            @PathVariable UUID sessionId, @PathVariable String personId, @RequestHeader("Idempotency-Key") UUID requestKey,
            @Valid @RequestBody InteractionRequest request) {
        var command = SessionCommand.interact(request.expectedVersion(), personId, request.actionId());
        var result = sessions.apply(identity.requireOwner(token), sessionId, requestKey, command);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    record InteractionRequest(@NotNull @Positive Long expectedVersion, @NotBlank @Size(max = 40) String actionId) { }
}
