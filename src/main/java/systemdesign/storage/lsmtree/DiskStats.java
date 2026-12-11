package systemdesign.storage.lsmtree;

/**
 * Contadores de I/O da árvore. A demo não grava em disco de verdade; ela conta o que seria gravado e lido.
 *
 * As três amplificações que decidem a escolha de uma estratégia de compaction:
 *  - escrita: bytes gravados em SSTables (flush + compaction) ÷ bytes que o usuário escreveu;
 *  - leitura: blocos lidos do disco por consulta;
 *  - espaço:  bytes em disco ÷ bytes dos dados vivos (sem versões velhas nem tombstones).
 */
public final class DiskStats {

    long userBytes;
    long walBytes;
    long fsyncs;
    long flushBytes;
    long compactionBytes;
    long compactions;

    long gets;
    long tablesChecked;
    long bloomSkips;
    long blockReads;

    public double writeAmplification() {
        return userBytes == 0 ? 0 : (double) (flushBytes + compactionBytes) / userBytes;
    }

    public double blockReadsPerGet() {
        return gets == 0 ? 0 : (double) blockReads / gets;
    }

    public double tablesCheckedPerGet() {
        return gets == 0 ? 0 : (double) tablesChecked / gets;
    }

    void resetReads() {
        gets = tablesChecked = bloomSkips = blockReads = 0;
    }
}
