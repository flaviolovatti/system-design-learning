package systemdesign.storage.objectstorage;

import java.util.Arrays;
import java.util.Random;

/**
 * Monte Carlo do envio de um objeto grande: PUT numa peça só × upload multipart.
 *
 * Modelo (premissas, não medições de um provedor):
 *  - cada conexão TCP sustenta {@code perConnMBps}; o enlace do cliente aguenta {@code linkMBps} no total;
 *  - falhas de rede são sem memória: a distância até a próxima falha, em bytes, é exponencial com média
 *    {@code meanBytesBetweenFailures}. Uma falha derruba a requisição em andamento;
 *  - cada requisição custa {@code requestOverheadS} (handshake, ida e volta).
 *
 * PUT único: uma conexão; se cair, recomeça do zero (o servidor descarta o que chegou).
 * Multipart: partes de {@code partBytes} em {@code parallel} conexões; se uma parte cair, só ela é reenviada.
 */
final class TransferSim {

    record Result(double meanSentRatio, double p99SentRatio, double meanSeconds, double p99Seconds, double meanRequests) {
    }

    private TransferSim() {
    }

    static Result singlePut(long objectBytes, double perConnMBps, double meanBytesBetweenFailures, double requestOverheadS, int runs, long seed) {
        Random rnd = new Random(seed);
        double[] sent = new double[runs], time = new double[runs];
        double reqs = 0;
        for (int r = 0; r < runs; r++) {
            double s = 0, t = 0;
            while (true) {
                reqs++;
                t += requestOverheadS;
                double fail = exp(rnd, meanBytesBetweenFailures);
                if (fail >= objectBytes) {
                    s += objectBytes;
                    t += objectBytes / (perConnMBps * 1e6);
                    break;
                }
                s += fail;
                t += fail / (perConnMBps * 1e6);
            }
            sent[r] = s / objectBytes;
            time[r] = t;
        }
        return summarize(sent, time, reqs / runs);
    }

    static Result multipart(long objectBytes, long partBytes, int parallel, double perConnMBps, double linkMBps,
                            double meanBytesBetweenFailures, double requestOverheadS, int runs, long seed) {
        Random rnd = new Random(seed);
        double bw = Math.min(perConnMBps, linkMBps / parallel) * 1e6;   // banda de cada conexão
        int parts = (int) ((objectBytes + partBytes - 1) / partBytes);
        double[] sent = new double[runs], time = new double[runs];
        double reqs = 0;
        for (int r = 0; r < runs; r++) {
            double[] workerFree = new double[parallel];               // quando cada conexão fica livre
            double s = 0;
            for (int p = 0; p < parts; p++) {
                long size = Math.min(partBytes, objectBytes - (long) p * partBytes);
                int w = 0;
                for (int i = 1; i < parallel; i++) if (workerFree[i] < workerFree[w]) w = i;
                double t = workerFree[w];
                while (true) {
                    reqs++;
                    t += requestOverheadS;
                    double fail = exp(rnd, meanBytesBetweenFailures);
                    if (fail >= size) {
                        s += size;
                        t += size / bw;
                        break;
                    }
                    s += fail;
                    t += fail / bw;
                }
                workerFree[w] = t;
            }
            double end = 0;
            for (double f : workerFree) end = Math.max(end, f);
            end += requestOverheadS;                                  // o CompleteMultipartUpload
            reqs += 2;                                                // initiate + complete
            sent[r] = s / objectBytes;
            time[r] = end;
        }
        return summarize(sent, time, reqs / runs);
    }

    private static double exp(Random rnd, double mean) {
        return -mean * Math.log(1 - rnd.nextDouble());
    }

    private static Result summarize(double[] sent, double[] time, double reqs) {
        double ms = Arrays.stream(sent).average().orElse(0), mt = Arrays.stream(time).average().orElse(0);
        Arrays.sort(sent);
        Arrays.sort(time);
        int i = (int) Math.ceil(0.99 * sent.length) - 1;
        return new Result(ms, sent[i], mt, time[i], reqs);
    }
}
