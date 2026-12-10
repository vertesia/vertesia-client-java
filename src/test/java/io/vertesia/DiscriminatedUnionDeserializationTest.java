package io.vertesia;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.vertesia.model.OAuthLoginNotFoundResponse;
import io.vertesia.model.OAuthLoginRequestNotFoundResponse;
import io.vertesia.model.OAuthLoginUserNotFoundResponse;
import org.junit.jupiter.api.Test;

/**
 * Deserializes a published discriminated union into its branch types.
 *
 * Offline by design — no environment, no credentials. What it checks is a property of the
 * generated code, so running it against a live server would only add flakiness. It belongs with
 * the generated client rather than the schema tests because the failure it guards against is
 * invisible from TypeScript: a schema that validates fine can still generate a client that cannot
 * tell one variant from another.
 *
 * OAuthLoginNotFoundResponse is published as a oneOf with an `error` discriminator: `user_not_found`
 * carries `ensure_user_url`, `not_found` carries `message`.
 */
class DiscriminatedUnionDeserializationTest {

    private static final String USER_NOT_FOUND =
            "{\"error\":\"user_not_found\",\"ensure_user_url\":\"https://auth.example/ensure\"}";
    private static final String NOT_FOUND =
            "{\"error\":\"not_found\",\"message\":\"The authorization request no longer exists\"}";

    @Test
    void deserializesTheFirstBranchIntoItsOwnType() {
        OAuthLoginNotFoundResponse response =
                JSON.getGson().fromJson(USER_NOT_FOUND, OAuthLoginNotFoundResponse.class);

        OAuthLoginUserNotFoundResponse branch =
                assertInstanceOf(
                        OAuthLoginUserNotFoundResponse.class, response.getActualInstance());
        assertEquals("https://auth.example/ensure", branch.getEnsureUserUrl());
    }

    @Test
    void deserializesTheSecondBranchIntoItsOwnType() {
        OAuthLoginNotFoundResponse response =
                JSON.getGson().fromJson(NOT_FOUND, OAuthLoginNotFoundResponse.class);

        OAuthLoginRequestNotFoundResponse branch =
                assertInstanceOf(
                        OAuthLoginRequestNotFoundResponse.class, response.getActualInstance());
        assertEquals("The authorization request no longer exists", branch.getMessage());
    }

    @Test
    void roundTripsWithoutLosingTheBranch() {
        OAuthLoginNotFoundResponse response =
                JSON.getGson().fromJson(USER_NOT_FOUND, OAuthLoginNotFoundResponse.class);
        String serialized = JSON.getGson().toJson(response);
        OAuthLoginNotFoundResponse again =
                JSON.getGson().fromJson(serialized, OAuthLoginNotFoundResponse.class);
        assertInstanceOf(OAuthLoginUserNotFoundResponse.class, again.getActualInstance());
    }

    /**
     * Payloads whose discriminator contradicts their body. Each matches exactly one branch
     * structurally, so accepting them would mean the client picked a branch without consulting the
     * discriminator it was given.
     *
     * The Java generator turns the `const` on the discriminator into an enum with a Gson adapter, so
     * it rejects them. The Go client does NOT — see the note in the Go test; that difference is a
     * generator property, not a spec one.
     */
    @Test
    void rejectsAPayloadWhoseDiscriminatorContradictsItsBody() {
        String notFoundWithEnsureUrl =
                "{\"error\":\"not_found\",\"ensure_user_url\":\"https://x\"}";
        assertThrows(
                Exception.class,
                () ->
                        JSON.getGson()
                                .fromJson(notFoundWithEnsureUrl, OAuthLoginNotFoundResponse.class));

        String userNotFoundWithMessage = "{\"error\":\"user_not_found\",\"message\":\"nope\"}";
        assertThrows(
                Exception.class,
                () ->
                        JSON.getGson()
                                .fromJson(
                                        userNotFoundWithMessage, OAuthLoginNotFoundResponse.class));

        String neitherBranchProperty = "{\"error\":\"user_not_found\"}";
        assertThrows(
                Exception.class,
                () ->
                        JSON.getGson()
                                .fromJson(neitherBranchProperty, OAuthLoginNotFoundResponse.class));
    }
}
