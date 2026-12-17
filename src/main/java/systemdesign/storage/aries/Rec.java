package systemdesign.storage.aries;

import java.util.Map;

/**
 * Um registro do write-ahead log.
 *
 * <p>O LSN aqui é a posição do registro no log (1, 2, 3…), o que basta para ordenar. Num banco
 * real ele é o deslocamento em bytes (é o que o Postgres chama de LSN), mas a regra é a mesma:
 * cresce sempre e identifica um ponto do histórico.
 *
 * <p>{@code prevLsn} encadeia os registros da mesma transação de trás para a frente, que é o
 * caminho do undo. {@code undoNext} só existe num CLR e aponta para o próximo registro a desfazer,
 * pulando o que já foi compensado. O log é <em>fisiológico</em>: físico na página (diz qual
 * página e qual posição) e lógico dentro dela (diz "some {@code delta}", não "escreva estes
 * bytes").
 */
record Rec(long lsn, long prevLsn, int tx, Kind kind, int page, int slot, int delta, long undoNext,
           Map<Integer, Long> att, Map<Integer, Long> dpt) {

    enum Kind { UPDATE, COMMIT, ABORT, CLR, END, CKPT_BEGIN, CKPT_END }

    /** Tamanho modelado do registro no disco (premissa: cabeçalho 24 B, update/CLR 48 B). */
    int bytes() {
        return switch (kind) {
            case UPDATE, CLR -> 48;
            case CKPT_END -> 24 + 16 * (att.size() + dpt.size());
            default -> 24;
        };
    }

    boolean redoable() {
        return kind == Kind.UPDATE || kind == Kind.CLR;
    }

    String show() {
        String head = String.format("%3d  %-10s", lsn, kind);
        return switch (kind) {
            case UPDATE -> head + String.format(" T%d  P%d.s%d %+d   prev=%d", tx, page, slot, delta, prevLsn);
            case CLR -> head + String.format(" T%d  P%d.s%d %+d   prev=%d undoNext=%d", tx, page, slot, delta, prevLsn, undoNext);
            case COMMIT, ABORT, END -> head + String.format(" T%d              prev=%d", tx, prevLsn);
            case CKPT_BEGIN -> head;
            case CKPT_END -> head + " ATT=" + att + " DPT=" + dpt;
        };
    }
}
