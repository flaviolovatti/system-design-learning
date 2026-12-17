package systemdesign.resilience.chaos;

/**
 * Perda de uma zona de disponibilidade, em modelo de fluxo segundo a segundo.
 *
 * <p>Premissas declaradas: 3 zonas × 10 instâncias × 100 req/s = 3.000 req/s de capacidade; a zona C cai no segundo 0;
 * até o health check do balanceador tirar a zona (detecção), 1/3 do tráfego continua indo para ela e falha; depois
 * as zonas A e B recebem tudo e recusam o que passar de 2.000 req/s. Com autoscaling, a reposição chega
 * {@code bootSec} segundos depois da detecção (decisão + boot + aquecimento, ver página 70), limitada pela cota.
 */
final class ZoneLoss {

    static final double ZONE_CAP = 1000, INSTANCE = 100;
    static final int T = 900;

    final double util;
    final int detectSec, bootSec, quota; // quota: instâncias no total; bootSec < 0 = sem autoscaling
    double failed, failedDetect;
    int secondsBad;

    ZoneLoss(double util, int detectSec, int bootSec, int quota) {
        this.util = util; this.detectSec = detectSec; this.bootSec = bootSec; this.quota = quota;
    }

    ZoneLoss run() {
        double load = util * 3 * ZONE_CAP;
        for (int t = 0; t < T; t++) {
            double served;
            if (t < detectSec) served = Math.min(load * 2 / 3, 2 * ZONE_CAP);
            else {
                double cap = 2 * ZONE_CAP;
                if (bootSec >= 0 && t >= detectSec + bootSec) {
                    double want = Math.ceil(load / 0.7 / INSTANCE); // volta a ~70% de utilização
                    double inst = Math.min(want, quota);
                    cap = Math.max(cap, inst * INSTANCE);
                }
                served = Math.min(load, cap);
            }
            double f = load - served;
            failed += f;
            if (f > 0.5) secondsBad++;
            if (t < detectSec) failedDetect += f;
        }
        return this;
    }
}
