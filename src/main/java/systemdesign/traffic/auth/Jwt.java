package systemdesign.traffic.auth;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * JWT mínimo com HMAC-SHA256 (HS256), feito só com as APIs do JDK.
 *
 * Formato: base64url(cabeçalho) . base64url(claims) . base64url(HMAC(chave, "cabeçalho.claims")).
 * O cabeçalho leva o {@code kid}: qual chave assinou. Quem valida procura a chave pelo kid,
 * recalcula o HMAC e compara em tempo constante. Nada disso precisa de rede: é o ponto do JWT.
 *
 * As claims aqui são só números e textos simples (sub, ver, iat, nbf, exp, roles), serializadas
 * num JSON plano. Não é uma biblioteca completa: serve para medir custo, tamanho e regras de validade.
 */
final class Jwt {

    static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    static final Base64.Decoder D64 = Base64.getUrlDecoder();

    /** Resultado da validação. */
    enum Check { OK, BAD_SIGNATURE, UNKNOWN_KID, EXPIRED, NOT_YET_VALID, MALFORMED }

    record Claims(String sub, long ver, long iat, long nbf, long exp, String roles) {
    }

    private Jwt() {
    }

    static String sign(String kid, byte[] key, Claims c) {
        String header = "{\"alg\":\"HS256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sub", c.sub());
        m.put("ver", c.ver());
        m.put("iat", c.iat());
        m.put("nbf", c.nbf());
        m.put("exp", c.exp());
        if (c.roles() != null && !c.roles().isEmpty()) m.put("roles", c.roles());
        String payload = toJson(m);
        String signingInput = enc(header) + "." + enc(payload);
        return signingInput + "." + B64.encodeToString(hmac(key, signingInput));
    }

    /** O kid do cabeçalho, sem validar nada. */
    static String kidOf(String token) {
        int dot = token.indexOf('.');
        if (dot < 0) return null;
        String header = new String(D64.decode(token.substring(0, dot)), StandardCharsets.UTF_8);
        int i = header.indexOf("\"kid\":\"");
        if (i < 0) return null;
        int j = header.indexOf('"', i + 7);
        return header.substring(i + 7, j);
    }

    /**
     * Valida assinatura e tempos. {@code now} é o relógio de QUEM valida; {@code leewaySec} é a
     * tolerância para diferença de relógio entre emissor e validador.
     */
    static Check verify(String token, Map<String, byte[]> keysByKid, long now, long leewaySec) {
        String[] parts = token.split("\\.");
        if (parts.length != 3) return Check.MALFORMED;
        String kid = kidOf(token);
        byte[] key = keysByKid.get(kid);
        if (key == null) return Check.UNKNOWN_KID;
        byte[] expected = hmac(key, parts[0] + "." + parts[1]);
        if (!MessageDigest.isEqual(expected, D64.decode(parts[2]))) return Check.BAD_SIGNATURE;
        Claims c = claims(token);
        if (now > c.exp() + leewaySec) return Check.EXPIRED;
        if (now + leewaySec < c.nbf()) return Check.NOT_YET_VALID;
        return Check.OK;
    }

    static Claims claims(String token) {
        String payload = new String(D64.decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
        return new Claims(str(payload, "sub"), num(payload, "ver"), num(payload, "iat"), num(payload, "nbf"),
                num(payload, "exp"), payload.contains("\"roles\"") ? str(payload, "roles") : "");
    }

    static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String enc(String s) {
        return B64.encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String toJson(Map<String, Object> m) {
        StringBuilder sb = new StringBuilder("{");
        for (Map.Entry<String, Object> e : m.entrySet()) {
            if (sb.length() > 1) sb.append(',');
            sb.append('"').append(e.getKey()).append("\":");
            if (e.getValue() instanceof String s) sb.append('"').append(s).append('"');
            else sb.append(e.getValue());
        }
        return sb.append('}').toString();
    }

    private static long num(String json, String field) {
        int i = json.indexOf("\"" + field + "\":") + field.length() + 3;
        int j = i;
        while (j < json.length() && (Character.isDigit(json.charAt(j)) || json.charAt(j) == '-')) j++;
        return Long.parseLong(json.substring(i, j));
    }

    private static String str(String json, String field) {
        int i = json.indexOf("\"" + field + "\":\"") + field.length() + 4;
        return json.substring(i, json.indexOf('"', i));
    }
}
