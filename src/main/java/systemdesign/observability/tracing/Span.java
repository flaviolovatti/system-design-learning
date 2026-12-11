package systemdesign.observability.tracing;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Um span: uma operação com início e fim dentro de um trace.
 *
 * Todo span de um trace carrega o mesmo traceId. O parentId aponta para o span que o chamou;
 * o span raiz (a requisição que entrou pelo gateway) não tem pai. Spans assíncronos (o consumidor
 * de uma fila) podem, em vez de pai, ter LINKS para o span que publicou a mensagem.
 *
 * Os tempos estão em microssegundos e são lidos do relógio da MÁQUINA onde o span rodou:
 * máquinas diferentes têm relógios diferentes (ver o cenário de clock skew).
 */
final class Span {

    final String traceId;
    final String spanId;
    String parentId;
    final String service;
    final String operation;
    final String host;
    long startUs;
    long endUs;
    boolean error;
    final List<String> links = new ArrayList<>();
    final Map<String, String> attributes = new LinkedHashMap<>();
    final List<Span> children = new ArrayList<>();

    Span(String traceId, String spanId, String parentId, String service, String operation, String host) {
        this.traceId = traceId;
        this.spanId = spanId;
        this.parentId = parentId;
        this.service = service;
        this.operation = operation;
        this.host = host;
    }

    long durationUs() {
        return endUs - startUs;
    }

    /** Cabeçalho W3C Trace Context que este span mandaria para quem ele chama. */
    String traceparent(boolean sampled) {
        return "00-" + traceId + "-" + spanId + "-" + (sampled ? "01" : "00");
    }

    /** Tamanho aproximado do span serializado como JSON (o formato desta demo; OTLP em protobuf é menor). */
    int serializedBytes() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"traceId\":\"").append(traceId).append("\",\"spanId\":\"").append(spanId)
                .append("\",\"parentSpanId\":\"").append(parentId == null ? "" : parentId)
                .append("\",\"name\":\"").append(operation).append("\",\"service\":\"").append(service)
                .append("\",\"start\":").append(startUs).append(",\"end\":").append(endUs)
                .append(",\"status\":\"").append(error ? "ERROR" : "OK").append("\",\"attributes\":{");
        attributes.forEach((k, v) -> sb.append('"').append(k).append("\":\"").append(v).append("\","));
        sb.append("}}");
        return sb.length();
    }
}
