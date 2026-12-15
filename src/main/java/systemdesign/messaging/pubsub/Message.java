package systemdesign.messaging.pubsub;

import java.util.Map;

/** Mensagem publicada: id único, chave de ordenação (pode ser null), atributos para filtro e tamanho. */
public record Message(long id, String key, Map<String, String> attrs, int bytes, long publishedAt) {
}
