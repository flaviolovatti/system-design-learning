package systemdesign.casestudies.collabedit;

/**
 * Uma operação de edição por posição: inserir um caractere em {@code pos} ou apagar o de {@code pos}.
 * {@code site} identifica quem editou e desempata inserções concorrentes na mesma posição.
 *
 * {@link #transform} é o coração do Operational Transformation: dada uma operação {@code a} e outra
 * {@code b} concorrente que já foi aplicada, devolve a versão de {@code a} que produz o mesmo efeito
 * pretendido no documento que já contém {@code b}.
 */
record Op(char kind, int pos, char ch, int site) {

    static final char INS = 'i', DEL = 'd', NOOP = 'n';

    static Op ins(int pos, char ch, int site) {
        return new Op(INS, pos, ch, site);
    }

    static Op del(int pos, int site) {
        return new Op(DEL, pos, ' ', site);
    }

    Op at(int newPos) {
        return new Op(kind, newPos, ch, site);
    }

    Op noop() {
        return new Op(NOOP, 0, ' ', site);
    }

    /** a' = T(a, b): a transformada contra b, que já foi aplicada. */
    static Op transform(Op a, Op b) {
        if (a.kind == NOOP || b.kind == NOOP) return a;
        if (a.kind == INS && b.kind == INS) {
            if (a.pos < b.pos || (a.pos == b.pos && a.site < b.site)) return a;   // empate: menor site fica antes
            return a.at(a.pos + 1);
        }
        if (a.kind == INS && b.kind == DEL) {
            return a.pos <= b.pos ? a : a.at(a.pos - 1);
        }
        if (a.kind == DEL && b.kind == INS) {
            return a.pos < b.pos ? a : a.at(a.pos + 1);
        }
        // DEL × DEL
        if (a.pos < b.pos) return a;
        if (a.pos > b.pos) return a.at(a.pos - 1);
        return a.noop();                                                        // os dois apagaram o mesmo caractere
    }

    void applyTo(StringBuilder doc) {
        if (kind == INS) doc.insert(pos, ch);
        else if (kind == DEL) doc.deleteCharAt(pos);
    }

    /** Aplicação "ingênua": usa a posição como veio, só corrigindo o que sairia do texto. */
    void applyNaively(StringBuilder doc) {
        if (kind == INS) doc.insert(Math.min(pos, doc.length()), ch);
        else if (kind == DEL && pos < doc.length()) doc.deleteCharAt(pos);
    }

    @Override
    public String toString() {
        return kind == INS ? "ins(" + pos + ",'" + ch + "')" : kind == DEL ? "del(" + pos + ")" : "noop";
    }
}
