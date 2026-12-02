package io.vertesia.webhooks;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.math.BigInteger;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECFieldFp;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.EllipticCurve;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A JSON Web Key Set, such as the one the STS publishes at {@code /.well-known/jwks.json}. Only its
 * P-256 EC keys sign webhooks; the RSA keys that sign tokens are kept but never used.
 *
 * <p>A key set is also a fixed {@link WebhookKeySource}, for tests.
 */
public final class WebhookJwks implements WebhookKeySource {
    /** A key of the set, as far as the verifier reads it. */
    public record Key(String kty, String kid, String crv, String x, String y) {}

    private final List<Key> keys;

    public WebhookJwks(List<Key> keys) {
        this.keys = List.copyOf(keys);
    }

    /**
     * Parses the JSON of a key set.
     *
     * @throws WebhookJwksException when it is not a key set
     */
    public static WebhookJwks parse(String json) {
        try {
            JsonElement root = JsonParser.parseString(json);
            if (!root.isJsonObject() || !root.getAsJsonObject().has("keys")) {
                throw new WebhookJwksException("The JWKS has no keys list");
            }
            JsonElement members = root.getAsJsonObject().get("keys");
            if (!members.isJsonArray()) {
                throw new WebhookJwksException("The JWKS has no keys list");
            }
            JsonArray array = members.getAsJsonArray();
            List<Key> keys = new ArrayList<>(array.size());
            for (JsonElement element : array) {
                if (element.isJsonObject()) {
                    JsonObject key = element.getAsJsonObject();
                    keys.add(
                            new Key(
                                    string(key, "kty"),
                                    string(key, "kid"),
                                    string(key, "crv"),
                                    string(key, "x"),
                                    string(key, "y")));
                }
            }
            return new WebhookJwks(keys);
        } catch (JsonParseException | IllegalStateException e) {
            throw new WebhookJwksException("The JWKS is not valid JSON", e);
        }
    }

    private static String string(JsonObject object, String name) {
        JsonElement value = object.get(name);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    public List<Key> keys() {
        return Collections.unmodifiableList(keys);
    }

    /** The P-256 EC key with the given {@code kid}, or null. */
    public Key findSigningKey(String kid) {
        for (Key key : keys) {
            if (kid.equals(key.kid()) && "EC".equals(key.kty()) && "P-256".equals(key.crv())) {
                return key;
            }
        }
        return null;
    }

    @Override
    public WebhookJwks keys(boolean refresh) {
        return this;
    }

    /** The public key of a P-256 JWK, or null when its coordinates are not a point of the curve. */
    static ECPublicKey publicKey(Key key) {
        try {
            byte[] x = WebhookSignatures.base64Url(key.x() == null ? "" : key.x());
            byte[] y = WebhookSignatures.base64Url(key.y() == null ? "" : key.y());
            if (x.length == 0 || x.length > 32 || y.length == 0 || y.length > 32) {
                return null;
            }
            ECPoint point = new ECPoint(new BigInteger(1, x), new BigInteger(1, y));
            ECParameterSpec p256 = P256.SPEC;
            if (!onCurve(point, p256.getCurve())) {
                return null;
            }
            return (ECPublicKey)
                    KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, p256));
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            return null;
        }
    }

    private static boolean onCurve(ECPoint point, EllipticCurve curve) {
        BigInteger p = ((ECFieldFp) curve.getField()).getP();
        BigInteger x = point.getAffineX();
        BigInteger y = point.getAffineY();
        if (x.compareTo(p) >= 0 || y.compareTo(p) >= 0) {
            return false;
        }
        BigInteger left = y.multiply(y).mod(p);
        BigInteger right = x.pow(3).add(curve.getA().multiply(x)).add(curve.getB()).mod(p);
        return left.equals(right);
    }

    private static final class P256 {
        static final ECParameterSpec SPEC = load();

        private static ECParameterSpec load() {
            try {
                AlgorithmParameters parameters = AlgorithmParameters.getInstance("EC");
                parameters.init(new ECGenParameterSpec("secp256r1"));
                return parameters.getParameterSpec(ECParameterSpec.class);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("P-256 is not available", e);
            }
        }
    }
}
