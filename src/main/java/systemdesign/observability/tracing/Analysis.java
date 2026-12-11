package systemdesign.observability.tracing;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * O que se faz com um trace depois de montado: desenhar a cascata, achar o caminho crítico,
 * detectar e corrigir relógios desalinhados.
 */
final class Analysis {

    private Analysis() {
    }

    /** Filhos síncronos: os que começam e terminam dentro do pai no tempo "verdadeiro" (o consumidor da fila fica de fora). */
    static List<Span> syncChildren(Span s) {
        List<Span> out = new ArrayList<>();
        for (Span c : s.children) if (!c.operation.startsWith("consumir")) out.add(c);
        return out;
    }

    /**
     * Caminho crítico: andando do fim do span para trás, a cada passo pega o filho que terminou por último
     * antes do cursor; o tempo entre o fim dele e o cursor é trabalho do próprio span. Filhos paralelos que
     * terminaram antes de o crítico começar não entram: acelerá-los não muda a latência.
     * Devolve quanto tempo de cada serviço está no caminho crítico.
     */
    static Map<String, Long> criticalPath(Span root) {
        Map<String, Long> acc = new LinkedHashMap<>();
        walk(root, root.endUs, acc);
        return acc;
    }

    private static void walk(Span s, long end, Map<String, Long> acc) {
        long cursor = Math.min(end, s.endUs);
        List<Span> kids = new ArrayList<>(syncChildren(s));
        while (true) {
            Span pick = null;
            for (Span c : kids) if (c.endUs <= cursor && (pick == null || c.endUs > pick.endUs)) pick = c;
            if (pick == null) break;
            kids.remove(pick);
            acc.merge(s.service, cursor - pick.endUs, Long::sum);
            walk(pick, pick.endUs, acc);
            cursor = pick.startUs;
        }
        acc.merge(s.service, Math.max(0, cursor - s.startUs), Long::sum);
    }

    /** Spans síncronos que aparecem começando antes do pai ou terminando depois dele. */
    static int skewViolations(List<Span> spans) {
        int n = 0;
        for (Span p : spans) for (Span c : syncChildren(p)) if (c.startUs < p.startUs || c.endUs > p.endUs) n++;
        return n;
    }

    /**
     * Correção como a do Jaeger: se um filho síncrono sai da janela do pai, desloca o filho e toda a
     * subárvore dele para que fique centrado dentro do pai. Assume que a rede gasta o mesmo tempo na ida e na volta.
     */
    static int fixSkew(Span root) {
        int[] shifted = {0};
        fix(root, shifted);
        return shifted[0];
    }

    private static void fix(Span p, int[] shifted) {
        for (Span c : syncChildren(p)) {
            if (c.startUs < p.startUs || c.endUs > p.endUs) {
                long delta = p.startUs + (p.durationUs() - c.durationUs()) / 2 - c.startUs;
                shift(c, delta);
                shifted[0]++;
            }
            fix(c, shifted);
        }
    }

    private static void shift(Span s, long delta) {
        s.startUs += delta;
        s.endUs += delta;
        for (Span c : s.children) shift(c, delta);
    }

    /** Cascata em texto, como a tela de um Jaeger. */
    static List<String> waterfall(Span root, int width) {
        List<String> out = new ArrayList<>();
        long t0 = root.startUs, total = Math.max(1, root.durationUs());
        draw(root, 0, t0, total, width, out);
        return out;
    }

    private static void draw(Span s, int depth, long t0, long total, int width, List<String> out) {
        int from = (int) Math.max(0, Math.round((double) (s.startUs - t0) / total * width));
        int len = Math.max(1, (int) Math.round((double) s.durationUs() / total * width));
        from = Math.min(from, width);
        len = Math.min(len, Math.max(1, width - from));
        String label = "  ".repeat(depth) + s.service + " " + s.operation;
        out.add(String.format("%-38s |%s%s%s| %7.1f ms%s", label.length() > 38 ? label.substring(0, 38) : label,
                " ".repeat(from), "█".repeat(len), " ".repeat(Math.max(0, width - from - len)), s.durationUs() / 1000.0, s.error ? "  ✕ erro" : ""));
        List<Span> kids = new ArrayList<>(syncChildren(s));
        kids.sort(Comparator.comparingLong(k -> k.startUs));
        for (Span c : kids) draw(c, depth + 1, t0, total, width, out);
    }
}
