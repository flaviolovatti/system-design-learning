package systemdesign.storage.backup;

/**
 * Modelo de tempo de recuperação (RTO). A demo mede o RPO de verdade (escritas perdidas no log);
 * o RTO depende de hardware e rede, então é calculado com premissas declaradas aqui:
 *
 *  - banco de 1 TB;
 *  - restaurar uma cópia completa: 250 MB/s da mesma região, 100 MB/s de outra região;
 *  - o banco gera 50 GB de WAL por dia, reaplicado a 100 MB/s;
 *  - promover a réplica: 60 s;
 *  - tempo até alguém perceber e decidir: 2 min (disco, há alarme), 15 min (DELETE errado),
 *    10 min (região fora), 30 min (ransomware).
 *
 * Os números mudam com outro hardware; a forma da conta (detecção + cópia + log) é o que importa.
 */
final class RecoveryModel {

    static final double DB_GB = 1_000, LOCAL_MBS = 250, REMOTE_MBS = 100, WAL_GB_PER_DAY = 50, REPLAY_MBS = 100;
    static final double FAILOVER_S = 60;

    enum Disaster {
        DISK("disco do primário morre", 120),
        BAD_DELETE("DELETE sem WHERE, notado em 15 min", 900),
        REGION("região inteira fora do ar", 600),
        RANSOMWARE("ransomware com credencial de admin", 1_800);

        final String label;
        final double detectS;

        Disaster(String label, double detectS) {
            this.label = label;
            this.detectS = detectS;
        }
    }

    /** Segundos para copiar a cópia completa e reaplicar {@code walSeconds} de log. */
    static double restoreSeconds(boolean remote, double walSeconds, double dbGb) {
        double copy = dbGb * 1_000 / (remote ? REMOTE_MBS : LOCAL_MBS);
        double walGb = WAL_GB_PER_DAY * dbGb / DB_GB * walSeconds / History.DAY;
        return copy + walGb * 1_000 / REPLAY_MBS;
    }

    static String hm(double seconds) {
        long m = Math.round(seconds / 60);
        return m < 60 ? m + " min" : String.format("%d h %02d min", m / 60, m % 60);
    }
}
