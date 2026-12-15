package systemdesign.casestudies.ridematching;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Estudo de caso: matching de corridas (estilo Uber), em 9 cenários.
 * Acompanhe a saída junto com docs/casestudies/73-ride-matching.html.
 *
 * Tudo roda numa cidade sintética (City): 20 × 20 km, um rio com três pontes e um centro quente.
 * As premissas de velocidade, demanda e comportamento estão declaradas nas classes.
 */
public class RideMatchingDemo {

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_estimates();
        scenario2_geoIndex();
        scenario3_straightVsRoad();
        scenario4_greedyVsBatch();
        scenario5_offers();
        scenario6_doubleBooking();
        scenario7_surge();
        scenario8_tripStateMachine();
        scenario9_trackingAndShards();
    }

    static void scenario1_estimates() {
        title("Cenário 1 — Requisitos e estimativas (premissas declaradas)");
        long tripsPerDay = 5_000_000L, driversPeak = 1_000_000L;
        int updateEverySec = 4, bytesPerUpdate = 60;
        double tripsPerSec = tripsPerDay / 86_400.0, peakTrips = tripsPerSec * 3;
        double updatesPerSec = (double) driversPeak / updateEverySec;
        System.out.printf("  premissas: %,d viagens/dia, %,d motoristas online no pico, posição a cada %d s, %d bytes por posição%n",
                tripsPerDay, driversPeak, updateEverySec, bytesPerUpdate);
        System.out.printf("  pedidos: %.0f/s em média, %.0f/s no pico (3×)%n", tripsPerSec, peakTrips);
        System.out.printf("  posições: %,.0f atualizações/s = %.1f MB/s entrando%n", updatesPerSec, updatesPerSec * bytesPerUpdate / 1e6);
        System.out.printf("  » Há %,.0f atualizações de posição para cada pedido: o sistema é dominado por escrita de posições, não por pedidos.%n",
                updatesPerSec / peakTrips);
        System.out.println("  » As posições são efêmeras: valem por segundos. Ficam em memória, por região, e não num banco com fsync por escrita.");
    }

    /** Premissa do custo de examinar um candidato na busca (distância + comparação), declarada e não medida. */
    static final int NS_PER_EXAMINED = 14;

    static void scenario2_geoIndex() {
        title("Cenário 2 — Índice geográfico em memória: 50 mil motoristas, buscar os 10 mais próximos");
        Random rnd = new Random(11);
        int n = 50_000;
        double[][] p = new double[n][];
        for (int i = 0; i < n; i++) p[i] = City.demandPoint(rnd);
        List<double[]> queries = new ArrayList<>();
        for (int i = 0; i < 5_000; i++) queries.add(City.demandPoint(rnd));
        System.out.printf("  %-14s %16s %16s %18s %16s%n", "", "examinados/busca", "busca (µs)*", "trocam de célula", "ops/update*");
        long exam = 0;
        for (double[] q : queries) {
            double[] best = new double[10];
            java.util.Arrays.fill(best, Double.MAX_VALUE);
            for (double[] d : p) {
                exam++;
                double dist = City.straight(q[0], q[1], d[0], d[1]);
                if (dist < best[9]) { best[9] = dist; java.util.Arrays.sort(best); }
            }
        }
        double scanUs = (double) exam / queries.size() * NS_PER_EXAMINED / 1e3;
        System.out.printf("  %-14s %16s %16.1f %18s %16s%n", "varrer todos", String.format("%,d", exam / queries.size()), scanUs, "—", "—");
        for (double cell : new double[]{0.25, 0.5, 1, 2}) {
            GridIndex idx = new GridIndex(cell);
            for (int i = 0; i < n; i++) idx.update(i, p[i][0], p[i][1]);
            idx.examined = 0; idx.queries = 0;
            for (double[] q : queries) idx.nearest(q[0], q[1], 10, 5, i -> true);
            double ex = (double) idx.examined / idx.queries;
            double qUs = ex * NS_PER_EXAMINED / 1e3;
            // 4 s a 30 km/h: cada motorista anda ~33 m
            Random mv = new Random(3);
            idx.updates = 0; idx.cellChanges = 0;
            double step = City.KM_PER_MIN / 60 * 4;
            for (int round = 0; round < 5; round++) {
                for (int i = 0; i < n; i++) {
                    double a = mv.nextDouble() * 2 * Math.PI;
                    double[] np = City.clamp(p[i][0] + Math.cos(a) * step, p[i][1] + Math.sin(a) * step);
                    p[i] = np;
                    idx.update(i, np[0], np[1]);
                }
            }
            // sobrescrever a posição = 1 operação; trocar de célula = sobrescrever + remover + inserir = 3
            double uUs = 1 + 2.0 * idx.cellChanges / idx.updates;
            System.out.printf("  %-14s %16.0f %16.1f %17.1f%% %16.2f%n", "grade " + fmtKm(cell), ex, qUs, 100.0 * idx.cellChanges / idx.updates, uUs);
        }
        System.out.printf("  * modelo, não medição: busca = examinados × %d ns; update = 1 operação, ou 3 quando troca de célula%n", NS_PER_EXAMINED);
        System.out.println("  » Célula pequena: busca olha poucos motoristas, mas mais gente troca de célula a cada atualização.");
        System.out.println("  » Célula grande: atualizar é quase sempre só sobrescrever a posição, mas a busca varre mais gente no centro.");
    }

    static void scenario3_straightVsRoad() {
        title("Cenário 3 — Mais perto em linha reta ≠ chega antes (o rio em x = 10 km, pontes em y = 3, 10 e 17)");
        double qx = 10.4, qy = 6.5;
        double[][] drivers = {{9.6, 6.5}, {12.0, 7.6}};
        String[] names = {"A (outra margem)", "B (mesma margem)"};
        System.out.printf("  passageiro em (%.1f, %.1f)%n", qx, qy);
        for (int i = 0; i < 2; i++) {
            double s = City.straight(qx, qy, drivers[i][0], drivers[i][1]);
            double road = City.roadSeconds(drivers[i][0], drivers[i][1], qx, qy) / 60;
            System.out.printf("    motorista %-18s linha reta %.1f km · pela malha %.1f km = %.1f min%n", names[i], s,
                    City.roadKm(drivers[i][0], drivers[i][1], qx, qy), road);
        }
        DispatchSim.Config straight = new DispatchSim.Config();
        straight.mode = DispatchSim.Mode.GULOSO_RETA;
        DispatchSim.Config road = new DispatchSim.Config();
        road.mode = DispatchSim.Mode.GULOSO_MALHA;
        DispatchSim.Result rs = DispatchSim.run(straight), rr = DispatchSim.run(road);
        System.out.printf("  1 hora, %d pedidos, 900 motoristas:%n", rs.requests);
        System.out.printf("    escolher pela linha reta:  chegada média %.1f min · p90 %.1f min · p99 %.1f min%n",
                rs.mean(rs.pickupSec) / 60, rs.pct(rs.pickupSec, .9) / 60, rs.pct(rs.pickupSec, .99) / 60);
        System.out.printf("    escolher pela malha:       chegada média %.1f min · p90 %.1f min · p99 %.1f min%n",
                rr.mean(rr.pickupSec) / 60, rr.pct(rr.pickupSec, .9) / 60, rr.pct(rr.pickupSec, .99) / 60);
        System.out.println("  » Na média a diferença é pequena: só os pedidos perto do rio caem nessa armadilha. Para eles, é a diferença");
        System.out.println("    entre 5 e 15 minutos. A busca no índice usa linha reta para achar candidatos; a escolha usa o ETA pela malha.");
    }

    static void scenario4_greedyVsBatch() {
        title("Cenário 4 — Despacho guloso × em lote (1 hora, 900 motoristas, pico de 3× no centro entre 20 e 40 min)");
        System.out.printf("  %-24s %12s %12s %12s %14s %14s %12s%n", "", "chegada", "chegada p90", "espera p/ ter", "espera total", "no pico p50", "no pico p90");
        System.out.printf("  %-24s %12s %12s %12s %14s %14s %12s%n", "", "(média)", "", "motorista", "(média)", "", "");
        DispatchSim.Config g = new DispatchSim.Config();
        g.mode = DispatchSim.Mode.GULOSO_MALHA;
        row("guloso (pela malha)", DispatchSim.run(g));
        for (int w : new int[]{2, 5, 10, 20, 30}) {
            DispatchSim.Config b = new DispatchSim.Config();
            b.mode = DispatchSim.Mode.LOTE;
            b.batchSeconds = w;
            row("lote de " + w + " s", DispatchSim.run(b));
        }
        System.out.println("  » O guloso dá a cada pedido o melhor motorista na hora; às vezes rouba o único motorista bom de um pedido");
        System.out.println("    que chega 1 s depois. O lote olha os pedidos juntos e minimiza a soma das chegadas.");
        System.out.println("  » Janela maior junta mais pedidos e melhora a atribuição, mas cada pedido espera a janela fechar.");
    }

    private static void row(String name, DispatchSim.Result r) {
        System.out.printf("  %-24s %10.1f m %10.1f m %11.1f s %12.1f m %12.1f m %10.1f m%n", name, r.mean(r.pickupSec) / 60, r.pct(r.pickupSec, .9) / 60,
                r.mean(r.assignWaitSec), r.mean(r.totalWaitSec) / 60, r.pct(r.peakTotalWait, .5) / 60, r.pct(r.peakTotalWait, .9) / 60);
    }

    static void scenario5_offers() {
        title("Cenário 5 — Oferecer ao motorista: aceite 70%, recusa 20%, sem resposta 10% (premissas)");
        System.out.printf("  %-34s %10s %10s %10s %16s %18s%n", "", "média", "p90", "p99", "ofertas/corrida", "aceites jogados fora");
        for (double timeout : new double[]{30, 15, 10}) {
            Offers.OfferResult r = Offers.offers(20_000, timeout, 1, 5);
            System.out.printf("  %-34s %8.1f s %8.1f s %8.1f s %16.2f %18.2f%n", "um por vez, expira em " + (int) timeout + " s", r.meanSec(), r.p90Sec(), r.p99Sec(), r.offersPerMatch(), r.wastedAccepts());
        }
        Offers.OfferResult par = Offers.offers(20_000, 15, 3, 5);
        System.out.printf("  %-34s %8.1f s %8.1f s %8.1f s %16.2f %18.2f%n", "3 ao mesmo tempo, expira em 15 s", par.meanSec(), par.p90Sec(), par.p99Sec(), par.offersPerMatch(), par.wastedAccepts());
        System.out.println("  » O timeout manda na cauda: quem ignora a oferta segura o passageiro até ela expirar.");
        System.out.println("  » Oferecer a vários de uma vez corta a espera, mas a maioria dos que aceitam ouve \"a corrida já foi\".");
    }

    static void scenario6_doubleBooking() {
        title("Cenário 6 — Dois despachantes, o mesmo motorista (10 mil pares de pedidos quase simultâneos)");
        Offers.RaceResult bad = Offers.race(10_000, false, 9), good = Offers.race(10_000, true, 9);
        System.out.printf("  ler, escolher e gravar:                %,6d motoristas com dois passageiros%n", bad.doubleBooked());
        System.out.printf("  UPDATE ... WHERE pedido IS NULL:       %,6d com dois passageiros · %,d retentativas com o próximo candidato%n", good.doubleBooked(), good.retries());
        System.out.println("  » A reserva tem que ser uma troca atômica do estado do motorista (livre → reservado), como o assento do exemplo 42.");
    }

    static void scenario7_surge() {
        title("Cenário 7 — Preço dinâmico por zona de 2 km (modelo declarado, guloso pela malha)");
        String[] names = {"sem preço dinâmico", "só racionar", "racionar + reposicionar", "+ atrair motoristas"};
        System.out.printf("  %-26s %10s %12s %10s %12s %12s %12s %14s%n", "", "pediram", "desistiram", "atendidos", "espera p50", "espera p90", "pico p90", "motoristas +");
        for (int v = 0; v < 4; v++) {
            DispatchSim.Config c = new DispatchSim.Config();
            c.surge = v >= 1; c.surgeRelocates = v >= 2; c.surgeAttracts = v == 3;
            DispatchSim.Result r = DispatchSim.run(c);
            System.out.printf("  %-26s %10s %12s %10s %10.1f m %10.1f m %10.1f m %14d%n", names[v], fmt(r.requests + r.priceDeclined), fmt(r.priceDeclined),
                    fmt(r.served), r.pct(r.totalWaitSec, .5) / 60, r.pct(r.totalWaitSec, .9) / 60, r.pct(r.peakTotalWait, .9) / 60, r.driversAdded);
        }
        System.out.println("  modelo: multiplicador = 1 + 0,5 × (pedidos ÷ motoristas livres − 1,5), entre 1 e 3; o passageiro aceita com");
        System.out.println("  probabilidade e^(−0,7 × (m − 1)); motoristas livres a até 2 zonas vão para a zona mais cara; atrair = (m − 1) × 4 por minuto.");
        System.out.println("  » Só racionar encurta a espera tirando gente da fila: 1 em cada 5 desiste pelo preço.");
        System.out.println("  » O efeito que justifica o preço dinâmico é mover e trazer oferta; aí quase todos são atendidos e a espera cai.");
    }

    static void scenario8_tripStateMachine() {
        title("Cenário 8 — A viagem como máquina de estados (10 mil viagens, eventos duplicados e fora de ordem)");
        Random rnd = new Random(21);
        int trips = 10_000, naiveWrong = 0, guardedWrong = 0, races = 0, raceDecidedByArrival = 0;
        int[] rejected = {0};
        for (int t = 0; t < trips; t++) {
            List<Trip.Event> truth = new ArrayList<>();
            long id = t * 10L;
            boolean race = rnd.nextDouble() < 0.03;             // passageiro cancela no mesmo instante em que o motorista inicia
            truth.add(new Trip.Event(id++, Trip.State.ATRIBUIDA));
            truth.add(new Trip.Event(id++, Trip.State.MOTORISTA_CHEGOU));
            Trip.State expected;
            if (race) {
                races++;
                truth.add(new Trip.Event(id++, Trip.State.EM_VIAGEM));
                truth.add(new Trip.Event(id++, Trip.State.CANCELADA));   // chegou 50 ms depois do início, na vida real
                truth.add(new Trip.Event(id++, Trip.State.CONCLUIDA));
                expected = Trip.State.CONCLUIDA;
            } else {
                truth.add(new Trip.Event(id++, Trip.State.EM_VIAGEM));
                truth.add(new Trip.Event(id++, Trip.State.CONCLUIDA));
                expected = Trip.State.CONCLUIDA;
            }
            List<Trip.Event> arrivals = new ArrayList<>(truth);
            for (int i = 0; i + 1 < arrivals.size(); i++) if (rnd.nextDouble() < 0.10) Collections.swap(arrivals, i, i + 1);
            for (int i = arrivals.size() - 1; i >= 0; i--) if (rnd.nextDouble() < 0.05) arrivals.add(i + 1 + rnd.nextInt(arrivals.size() - i), arrivals.get(i));
            if (Trip.naive(arrivals) != expected) naiveWrong++;
            Trip.State g = Trip.guarded(arrivals, rejected);
            if (g != expected) {
                guardedWrong++;
                if (race) raceDecidedByArrival++;
            }
        }
        System.out.printf("  ingênuo (último evento ganha):   %,d de %,d viagens terminam num estado errado ou impossível%n", naiveWrong, trips);
        System.out.printf("  guardado (dono único, transições válidas, dedup por id, segura o adiantado): %,d diferentes do mundo real%n", guardedWrong);
        System.out.printf("    todos (%d de %d) são cancelamentos simultâneos ao início em que o cancelamento chegou primeiro ao dono da viagem;%n", raceDecidedByArrival, races);
        System.out.printf("    %,d eventos recusados por transição impossível (o perdedor recebe a resposta e o app se corrige)%n", rejected[0]);
        System.out.println("  » O guardado nunca termina num estado impossível. Quando passageiro e motorista disputam, quem decide é a");
        System.out.println("    ordem em que o dono da viagem aplica os eventos, e os dois apps ficam sabendo do resultado.");
    }

    static void scenario9_trackingAndShards() {
        title("Cenário 9 — Rastreamento ao vivo e particionamento por região");
        // rastreamento: posição a cada 4 s × só quando a previsão erra mais de 50 m
        Random rnd = new Random(31);
        long periodic = 0, reckoning = 0;
        double maxErr = 0;
        for (int trip = 0; trip < 500; trip++) {
            double x = 0, y = 0, vx = 0, vy = 0, lastX = 0, lastY = 0, lastVx = 0, lastVy = 0, sinceSent = 0;
            double speed = City.KM_PER_MIN / 60;               // km por segundo
            int dir = rnd.nextInt(4);
            int duration = 600 + rnd.nextInt(900);
            for (int s = 0; s < duration; s++) {
                if (rnd.nextDouble() < 1.0 / 90) dir = (dir + (rnd.nextBoolean() ? 1 : 3)) % 4;   // vira numa esquina
                double v = rnd.nextDouble() < 1.0 / 60 ? 0 : speed;                                   // às vezes para no semáforo
                vx = dir == 0 ? v : dir == 2 ? -v : 0;
                vy = dir == 1 ? v : dir == 3 ? -v : 0;
                x += vx; y += vy;
                sinceSent++;
                if (s % 4 == 0) periodic++;
                double px = lastX + lastVx * sinceSent, py = lastY + lastVy * sinceSent;
                double err = Math.hypot(px - x, py - y) * 1000;
                if (err > 50 || s == 0) {
                    reckoning++;
                    lastX = x; lastY = y; lastVx = vx; lastVy = vy; sinceSent = 0;
                } else maxErr = Math.max(maxErr, err);
            }
        }
        System.out.printf("  500 viagens: posição a cada 4 s = %,d mensagens · só quando a previsão erra > 50 m = %,d (%.1f× menos), erro máximo na tela %.0f m%n",
                periodic, reckoning, (double) periodic / reckoning, maxErr);
        System.out.println("  » Cada posição vai para um único passageiro (o da viagem), pela conexão aberta do exemplo 34.");

        // particionamento: regiões fixas × cortadas na mediana da carga (árvore k-d)
        Random d = new Random(41);
        int pts = 200_000;
        double[][] req = new double[pts][];
        for (int i = 0; i < pts; i++) req[i] = City.demandPoint(d);
        System.out.printf("  %-36s %8s %14s %26s%n", "shards (cidade de 20 × 20 km)", "regiões", "maior ÷ média", "buscas de 2 km que cruzam");
        shardRow("4 quadrados fixos de 10 km", grid(2), req);
        shardRow("16 quadrados fixos de 5 km", grid(4), req);
        shardRow("16 cortados na mediana da carga", kd(req, 16), req);
        System.out.println("  » O centro concentra a demanda: com 16 quadrados fixos, um shard leva 3× a média.");
        System.out.println("  » Cortar na mediana equilibra a carga, mas as regiões do centro ficam pequenas e quase toda busca precisa");
        System.out.println("    olhar o shard vizinho. Shards grandes (uma cidade, uma metrópole) cruzam menos; o equilíbrio vem de dividir só o que esquenta.");
    }

    /** Regiões {x, y, largura, altura}. */
    private static List<double[]> grid(int k) {
        List<double[]> out = new ArrayList<>();
        double s = City.SIZE / k;
        for (int gy = 0; gy < k; gy++) for (int gx = 0; gx < k; gx++) out.add(new double[]{gx * s, gy * s, s, s});
        return out;
    }

    /** Divide sempre a região mais carregada no lado maior, na mediana dos pontos dela. */
    private static List<double[]> kd(double[][] req, int leaves) {
        List<double[]> out = new ArrayList<>();
        out.add(new double[]{0, 0, City.SIZE, City.SIZE});
        while (out.size() < leaves) {
            double[] heavy = null;
            long most = -1;
            for (double[] r : out) { long l = load(r, req); if (l > most) { most = l; heavy = r; } }
            out.remove(heavy);
            boolean alongX = heavy[2] >= heavy[3];
            List<Double> vals = new ArrayList<>();
            for (double[] p : req) if (inside(heavy, p)) vals.add(alongX ? p[0] : p[1]);
            Collections.sort(vals);
            double cut = vals.get(vals.size() / 2);
            if (alongX) {
                out.add(new double[]{heavy[0], heavy[1], cut - heavy[0], heavy[3]});
                out.add(new double[]{cut, heavy[1], heavy[0] + heavy[2] - cut, heavy[3]});
            } else {
                out.add(new double[]{heavy[0], heavy[1], heavy[2], cut - heavy[1]});
                out.add(new double[]{heavy[0], cut, heavy[2], heavy[1] + heavy[3] - cut});
            }
        }
        return out;
    }

    private static boolean inside(double[] r, double[] p) {
        return p[0] >= r[0] && p[0] < r[0] + r[2] && p[1] >= r[1] && p[1] < r[1] + r[3];
    }

    private static long load(double[] r, double[][] req) {
        long c = 0;
        for (double[] p : req) if (inside(r, p)) c++;
        return c;
    }

    private static void shardRow(String name, List<double[]> regions, double[][] req) {
        long max = 0, sum = 0;
        for (double[] r : regions) { long l = load(r, req); max = Math.max(max, l); sum += l; }
        long cross = 0;
        for (double[] p : req) {
            for (double[] r : regions) {
                if (inside(r, p)) {
                    double toEdge = Math.min(edgeDist(p[0], r[0], r[2]), edgeDist(p[1], r[1], r[3]));
                    if (toEdge < 2) cross++;
                    break;
                }
            }
        }
        System.out.printf("  %-36s %8d %14.2f %25.1f%%%n", name, regions.size(), max / ((double) sum / regions.size()), 100.0 * cross / req.length);
    }

    /** Distância até a borda interna mais próxima (a borda da cidade não conta: não há shard do outro lado). */
    private static double edgeDist(double v, double start, double size) {
        double best = Double.MAX_VALUE;
        if (start > 1e-9) best = Math.min(best, v - start);
        if (start + size < City.SIZE - 1e-9) best = Math.min(best, start + size - v);
        return best;
    }

    static String fmtKm(double km) {
        return km < 1 ? (int) (km * 1000) + " m" : (int) km + " km";
    }

    static String fmt(long v) {
        return String.format("%,d", v);
    }
}
