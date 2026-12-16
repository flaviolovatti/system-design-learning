package systemdesign.partitioning.actors;

import java.util.HashSet;
import java.util.Set;

/**
 * Cenário 4: onde ativar cada ator e como achá-lo depois.
 *
 * <p>8 silos, 400 partidas (GameActor) e 8.000 jogadores (PlayerActor), 20 por partida. Cada jogador recebe
 * 1 mensagem/s do cliente (pelo gateway em que o cliente está conectado) e repassa 1 mensagem/s à partida.
 * Os atores são ativados na ordem em que os jogadores chegam (embaralhada). A partida é ativada pela
 * primeira chamada de um jogador dela. Gateways: aleatório, por partida (matchmaking manda os jogadores de
 * uma partida ao mesmo gateway) ou desigual (30% das conexões num silo).
 */
final class Placement {
    private Placement() {
    }

    static final int SILOS = 8, GAMES = 400, PER_GAME = 20, PLAYERS = GAMES * PER_GAME;

    enum Strategy { RANDOM, PREFER_LOCAL, HASH, LEAST_OF_TWO }

    enum Gateways { RANDOM, BY_GAME, SKEWED }

    record Result(Strategy s, Gateways g, double remoteClientPct, double remoteGamePct, double loadMaxOverAvg,
                  double actsMaxOverAvg, int maxLoad, int avgLoad) {
    }

    static long mix(long x) {
        long z = x + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** Ids: jogador p = p; partida g = 1.000.000 + g. */
    static int hashSilo(long id, int silos) {
        return (int) ((mix(id) >>> 1) % silos);
    }

    /** Dono da entrada de diretório: rendezvous (maior peso), como no exemplo 71. */
    static int directoryOwner(long id, int silos) {
        int best = 0;
        long bw = Long.MIN_VALUE;
        for (int s = 0; s < silos; s++) {
            long w = mix(id * 1_000_003L + s);
            if (w > bw) {
                bw = w;
                best = s;
            }
        }
        return best;
    }

    static int[] gateways(Gateways g, Rng rng) {
        int[] gw = new int[PLAYERS];
        for (int p = 0; p < PLAYERS; p++) {
            gw[p] = switch (g) {
                case RANDOM -> rng.nextInt(SILOS);
                case BY_GAME -> (p / PER_GAME) % SILOS;
                // o balanceador manda 30% das conexões ao silo 0 e divide o resto
                case SKEWED -> rng.nextDouble() < 0.30 ? 0 : 1 + rng.nextInt(SILOS - 1);
            };
        }
        return gw;
    }

    static int[] order(Rng rng) {
        int[] o = new int[PLAYERS];
        for (int i = 0; i < PLAYERS; i++) o[i] = i;
        for (int i = PLAYERS - 1; i > 0; i--) {
            int j = rng.nextInt(i + 1);
            int t = o[i];
            o[i] = o[j];
            o[j] = t;
        }
        return o;
    }

    static Result run(Strategy st, Gateways gws, long seed) {
        Rng rng = new Rng(seed);
        int[] gw = gateways(gws, rng);
        int[] ord = order(rng);
        Rng pick = new Rng(seed + 1);
        int[] playerSilo = new int[PLAYERS];
        int[] gameSilo = new int[GAMES];
        java.util.Arrays.fill(gameSilo, -1);
        int[] acts = new int[SILOS];
        for (int p : ord) {
            playerSilo[p] = place(st, p, gw[p], acts, pick);
            acts[playerSilo[p]]++;
            int g = p / PER_GAME;
            if (gameSilo[g] < 0) {
                gameSilo[g] = place(st, 1_000_000L + g, playerSilo[p], acts, pick);
                acts[gameSilo[g]]++;
            }
        }
        int[] load = new int[SILOS];
        int remoteClient = 0, remoteGame = 0;
        for (int p = 0; p < PLAYERS; p++) {
            load[playerSilo[p]] += 1;
            load[gameSilo[p / PER_GAME]] += 1;
            if (gw[p] != playerSilo[p]) remoteClient++;
            if (playerSilo[p] != gameSilo[p / PER_GAME]) remoteGame++;
        }
        int maxL = 0, maxA = 0;
        long sumL = 0, sumA = 0;
        for (int s = 0; s < SILOS; s++) {
            maxL = Math.max(maxL, load[s]);
            maxA = Math.max(maxA, acts[s]);
            sumL += load[s];
            sumA += acts[s];
        }
        double avgL = sumL / (double) SILOS, avgA = sumA / (double) SILOS;
        return new Result(st, gws, 100.0 * remoteClient / PLAYERS, 100.0 * remoteGame / PLAYERS, maxL / avgL, maxA / avgA,
                maxL, (int) Math.round(avgL));
    }

    static int place(Strategy st, long id, int caller, int[] acts, Rng pick) {
        return switch (st) {
            case RANDOM -> pick.nextInt(SILOS);
            case PREFER_LOCAL -> caller;
            case HASH -> hashSilo(id, SILOS);
            case LEAST_OF_TWO -> {
                int a = pick.nextInt(SILOS), b = pick.nextInt(SILOS);
                yield acts[b] < acts[a] ? b : a;
            }
        };
    }

    record Directory(long callsPerSec, long remoteLookupsPerSecNoCache, long lookupsToWarmCache, double ownerMaxOverAvg) {
    }

    /** Diretório: cada chamada precisa saber o silo do ator; o dono da entrada é o rendezvous do id. */
    static Directory directory(Gateways gws, long seed) {
        Rng rng = new Rng(seed);
        int[] gw = gateways(gws, rng);
        int[] ord = order(rng);
        Rng pick = new Rng(seed + 1);
        int[] playerSilo = new int[PLAYERS];
        int[] acts = new int[SILOS];
        for (int p : ord) {
            playerSilo[p] = place(Strategy.RANDOM, p, gw[p], acts, pick);
        }
        long calls = 0, remote = 0;
        Set<Long> pairs = new HashSet<>();
        int[] owned = new int[SILOS];
        for (int p = 0; p < PLAYERS; p++) owned[directoryOwner(p, SILOS)]++;
        for (int g = 0; g < GAMES; g++) owned[directoryOwner(1_000_000L + g, SILOS)]++;
        for (int p = 0; p < PLAYERS; p++) {
            long gameId = 1_000_000L + p / PER_GAME;
            // cliente → jogador, resolvido no gateway
            calls++;
            if (gw[p] != directoryOwner(p, SILOS)) remote++;
            pairs.add(((long) gw[p] << 40) | p);
            // jogador → partida, resolvido no silo do jogador
            calls++;
            if (playerSilo[p] != directoryOwner(gameId, SILOS)) remote++;
            pairs.add(((long) playerSilo[p] << 40) | gameId);
        }
        int max = 0;
        for (int o : owned) max = Math.max(max, o);
        return new Directory(calls, remote, pairs.size(), max / ((PLAYERS + GAMES) / (double) SILOS));
    }
}
