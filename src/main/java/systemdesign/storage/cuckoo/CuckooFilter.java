package systemdesign.storage.cuckoo;

import java.util.ArrayList;
import java.util.List;

/**
 * Cuckoo filter: uma tabela de m buckets com b slots, cada slot guardando um fingerprint de f bits.
 *
 * Inserir põe o fingerprint num dos dois buckets candidatos. Se os dois estão cheios, expulsa
 * ("kick") um fingerprint ao acaso e o leva para o bucket alternativo dele, repetindo até achar
 * lugar ou estourar maxKicks. Ao estourar, o último expulso fica num slot de reserva (victim),
 * para que nada já confirmado vire falso negativo, e o filtro passa a recusar novas inserções.
 *
 * Consultar lê no máximo os dois buckets. Remover apaga uma cópia do fingerprint, o que um
 * Bloom filter não consegue fazer.
 */
final class CuckooFilter {

    /** Um passo do caminho de uma inserção, para o cenário passo a passo. */
    record Move(int fp, int from, int to, int slot) {
    }

    /** OK: entrou. STASHED: entrou, mas estourou maxKicks e o último expulso foi para a reserva (filtro cheio). FULL: recusada. */
    enum Result { OK, STASHED, FULL }

    final int m;          // buckets (potência de 2)
    final int b;          // slots por bucket
    final int f;          // bits de fingerprint
    final int maxKicks;
    private final int[] table;
    private final CuckooHash.SplitMix rng;

    int count;
    long kicks;
    long bucketReads;
    boolean victimUsed;
    int victimFp;
    int victimIndex;
    List<Move> trace;     // não nulo só quando o cenário quer ver o caminho

    CuckooFilter(int m, int b, int f, int maxKicks, long seed) {
        if (Integer.bitCount(m) != 1) throw new IllegalArgumentException("m precisa ser potência de 2");
        this.m = m;
        this.b = b;
        this.f = f;
        this.maxKicks = maxKicks;
        this.table = new int[m * b];
        this.rng = new CuckooHash.SplitMix(seed);
    }

    int slots() {
        return m * b;
    }

    double load() {
        return (double) count / slots();
    }

    long memoryBits() {
        return (long) m * b * f;
    }

    int fp(String key) {
        return CuckooHash.fingerprint(CuckooHash.hash64(key, CuckooHash.SEED_KEY), f);
    }

    int i1(String key) {
        return CuckooHash.index1(CuckooHash.hash64(key, CuckooHash.SEED_KEY), m);
    }

    int i2(String key) {
        return CuckooHash.alt(i1(key), fp(key), m);
    }

    /** Depois de um STASHED, o filtro fica cheio até uma remoção abrir espaço. */
    Result insert(String key) {
        long h = CuckooHash.hash64(key, CuckooHash.SEED_KEY);
        return insertFp(CuckooHash.fingerprint(h, f), CuckooHash.index1(h, m));
    }

    private Result insertFp(int fp, int i1) {
        if (victimUsed) return Result.FULL;
        int i2 = CuckooHash.alt(i1, fp, m);
        if (put(i1, fp) || put(i2, fp)) {
            count++;
            return Result.OK;
        }
        int i = rng.below(2) == 0 ? i1 : i2;
        for (int n = 0; n < maxKicks; n++) {
            int slot = rng.below(b);
            int old = table[i * b + slot];
            table[i * b + slot] = fp;
            kicks++;
            int to = CuckooHash.alt(i, old, m);
            if (trace != null) trace.add(new Move(old, i, to, slot));
            fp = old;
            i = to;
            if (put(i, fp)) {
                count++;
                return Result.OK;
            }
        }
        victimUsed = true;      // o último expulso fica na reserva: nenhum falso negativo
        victimFp = fp;
        victimIndex = i;
        count++;
        return Result.STASHED;
    }

    private boolean put(int i, int fp) {
        for (int s = 0; s < b; s++) {
            if (table[i * b + s] == 0) {
                table[i * b + s] = fp;
                return true;
            }
        }
        return false;
    }

    private boolean has(int i, int fp) {
        bucketReads++;
        for (int s = 0; s < b; s++) if (table[i * b + s] == fp) return true;
        return false;
    }

    boolean contains(String key) {
        long h = CuckooHash.hash64(key, CuckooHash.SEED_KEY);
        int fp = CuckooHash.fingerprint(h, f), i1 = CuckooHash.index1(h, m);
        if (has(i1, fp)) return true;
        int i2 = CuckooHash.alt(i1, fp, m);
        if (i2 != i1 && has(i2, fp)) return true;
        return victimUsed && victimFp == fp && (victimIndex == i1 || victimIndex == i2);
    }

    /** Quantas cópias do fingerprint estão nos dois buckets (contagem aproximada, até 2b). */
    int count(String key) {
        long h = CuckooHash.hash64(key, CuckooHash.SEED_KEY);
        int fp = CuckooHash.fingerprint(h, f), i1 = CuckooHash.index1(h, m), i2 = CuckooHash.alt(i1, fp, m);
        int c = 0;
        for (int s = 0; s < b; s++) {
            if (table[i1 * b + s] == fp) c++;
            if (i2 != i1 && table[i2 * b + s] == fp) c++;
        }
        if (victimUsed && victimFp == fp && (victimIndex == i1 || victimIndex == i2)) c++;
        return c;
    }

    /** Apaga uma cópia do fingerprint. Não sabe se a chave entrou mesmo: só compara fingerprints. */
    boolean delete(String key) {
        long h = CuckooHash.hash64(key, CuckooHash.SEED_KEY);
        int fp = CuckooHash.fingerprint(h, f), i1 = CuckooHash.index1(h, m), i2 = CuckooHash.alt(i1, fp, m);
        if (victimUsed && victimFp == fp && (victimIndex == i1 || victimIndex == i2)) {
            victimUsed = false;
            count--;
            return true;
        }
        if (remove(i1, fp) || remove(i2, fp)) {
            count--;
            if (victimUsed) {           // abriu espaço: tenta devolver a reserva à tabela
                victimUsed = false;
                count--;
                insertFp(victimFp, victimIndex);
            }
            return true;
        }
        return false;
    }

    private boolean remove(int i, int fp) {
        for (int s = 0; s < b; s++) {
            if (table[i * b + s] == fp) {
                table[i * b + s] = 0;
                return true;
            }
        }
        return false;
    }

    int at(int bucket, int slot) {
        return table[bucket * b + slot];
    }

    List<Move> startTrace() {
        trace = new ArrayList<>();
        return trace;
    }
}
