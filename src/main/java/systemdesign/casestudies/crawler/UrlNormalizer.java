package systemdesign.casestudies.crawler;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Normalização de URL: escrever o mesmo endereço sempre do mesmo jeito, antes de perguntar "já vi?".
 *
 *   HTTP://Site3.Example:80/artigo/7?ref=home&lang=pt#comentarios
 *   → http://site3.example/artigo/7?lang=pt&ref=home
 *
 *  - esquema e host em minúsculas (o caminho, não: ele pode diferenciar maiúsculas);
 *  - porta padrão (:80, :443) removida;
 *  - #fragmento removido (ele nunca vai ao servidor);
 *  - parâmetros em ordem alfabética;
 *  - parâmetros de sessão e rastreamento removidos (sid, sessionid, utm_*): mudam a URL, não a página.
 */
final class UrlNormalizer {

    private UrlNormalizer() {
    }

    static String normalize(String url) {
        return normalize(url, true);
    }

    static String normalize(String url, boolean stripSession) {
        String u = url;
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        int schemeEnd = u.indexOf("://");
        String scheme = u.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
        String rest = u.substring(schemeEnd + 3);
        int slash = rest.indexOf('/');
        String host = (slash < 0 ? rest : rest.substring(0, slash)).toLowerCase(Locale.ROOT);
        String pathAndQuery = slash < 0 ? "/" : rest.substring(slash);
        if (host.endsWith(":80") && scheme.equals("http")) host = host.substring(0, host.length() - 3);
        if (host.endsWith(":443") && scheme.equals("https")) host = host.substring(0, host.length() - 4);
        int q = pathAndQuery.indexOf('?');
        String path = q < 0 ? pathAndQuery : pathAndQuery.substring(0, q);
        String query = q < 0 ? "" : pathAndQuery.substring(q + 1);
        String cleanQuery = Arrays.stream(query.split("&"))
                .filter(p -> !p.isEmpty())
                .filter(p -> !stripSession || (!p.startsWith("sid=") && !p.startsWith("sessionid=") && !p.startsWith("utm_")))
                .sorted()
                .collect(Collectors.joining("&"));
        return scheme + "://" + host + path + (cleanQuery.isEmpty() ? "" : "?" + cleanQuery);
    }

    static String hostOf(String url) {
        int start = url.indexOf("://") + 3;
        int end = url.indexOf('/', start);
        String h = (end < 0 ? url.substring(start) : url.substring(start, end)).toLowerCase(Locale.ROOT);
        int colon = h.indexOf(':');
        return colon < 0 ? h : h.substring(0, colon);
    }

    static String pathOf(String url) {
        int start = url.indexOf("://") + 3;
        int end = url.indexOf('/', start);
        return end < 0 ? "/" : url.substring(end);
    }
}
