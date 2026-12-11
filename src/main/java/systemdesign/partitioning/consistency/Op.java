package systemdesign.partitioning.consistency;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Uma operação de um histórico, como o Jepsen registra: quem fez, o quê, quando começou e quando terminou.
 *
 * Num registrador (uma chave), uma escrita grava {@code value} e uma leitura devolve {@code value}.
 * Toda escrita grava um valor único, então dá para saber exatamente de qual escrita cada leitura veio.
 * O valor 0 é o inicial, antes de qualquer escrita.
 *
 * O cliente só enxerga o intervalo [start, end]: em algum instante dentro dele a operação "aconteceu".
 * Ser linearizável é existir uma escolha desses instantes que explique todos os resultados.
 */
public record Op(int id, int client, boolean write, int value, double start, double end) {

    public String show() {
        return String.format(Locale.ROOT, "%s %s%-5d [%6.1f, %6.1f] ms", "C" + client, write ? "w " : "r→", value, start, end);
    }

    /** Ordena por início e renumera os ids de 0 a n-1 (o verificador usa o id como posição num bitmask). */
    static List<Op> normalize(List<Op> ops) {
        List<Op> sorted = new ArrayList<>(ops);
        sorted.sort(Comparator.comparingDouble(Op::start).thenComparingInt(Op::client));
        List<Op> out = new ArrayList<>();
        for (int i = 0; i < sorted.size(); i++) {
            Op o = sorted.get(i);
            out.add(new Op(i, o.client(), o.write(), o.value(), o.start(), o.end()));
        }
        return out;
    }

    /** Quantas operações estão em andamento, em média, no meio de cada operação (o "grau de concorrência"). */
    static double concurrency(List<Op> h) {
        double sum = 0;
        for (Op a : h) {
            double mid = (a.start() + a.end()) / 2;
            for (Op b : h) if (b.start() <= mid && mid <= b.end()) sum++;
        }
        return sum / h.size();
    }
}
