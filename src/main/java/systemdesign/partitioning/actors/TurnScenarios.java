package systemdesign.partitioning.actors;

/** Cenários 1, 2 e 6: usam o {@link Runtime} (turnos, reentrância e ator quente). */
final class TurnScenarios {
    private TurnScenarios() {
    }

    // ------------------------------------------------------------------ cenário 1: contador
    record CounterResult(long finalValue, int ops, long durationUs, long p50, long p99, int activations) {
    }

    /** Roteiro do simulador: 3 clientes mandam inc em 0, 0,2 e 0,4 ms; E/S de 2 ms no meio do turno. */
    static Runtime counterScript(boolean reentrant) {
        Runtime rt = new Runtime();
        rt.tracing = true;
        rt.idle = 20_000;
        rt.define("C", reentrant, 0, (self, ctx, msg, arg) -> {
            long v = self.state;
            rt.trace("C: lê " + v + ", espera o banco (2 ms)");
            ctx.await(2_000, () -> {
                self.state = v + 1;
                rt.trace("C: grava " + self.state);
                ctx.reply(self.state);
            });
        });
        for (int i = 0; i < 3; i++) {
            int c = i + 1;
            rt.at(i * 200L, () -> {
                rt.trace("cliente " + c + " manda inc");
                rt.send("C", "inc", 0, null, v -> rt.trace("cliente " + c + " recebe " + v));
            });
        }
        rt.run();
        return rt;
    }

    /** 50 clientes em laço fechado, 20 incrementos cada; E/S de 1 a 3 ms no meio do turno. */
    static CounterResult counterLoad(boolean reentrant, int keys, long seed) {
        Runtime rt = new Runtime();
        Rng rng = new Rng(seed);
        int clients = 50, each = 20;
        for (int k = 0; k < keys; k++) {
            rt.define("C" + k, reentrant, 0, (self, ctx, msg, arg) -> {
                long v = self.state;
                ctx.await(1_000 + rng.nextInt(2_001), () -> {
                    self.state = v + 1;
                    ctx.reply(self.state);
                });
            });
        }
        Stats lat = new Stats();
        long[] last = {0};
        for (int c = 0; c < clients; c++) {
            String target = "C" + (c % keys);
            Runnable[] loop = new Runnable[1];
            int[] left = {each};
            loop[0] = () -> {
                long t0 = rt.now;
                rt.send(target, "inc", 0, null, v -> {
                    lat.add(rt.now - t0);
                    last[0] = rt.now;
                    if (--left[0] > 0) loop[0].run();
                });
            };
            rt.at(c * 10L, loop[0]);
        }
        rt.run();
        long sum = 0;
        int acts = 0;
        for (Runtime.Actor a : rt.actors.values()) {
            sum += a.state;
            acts += a.activations;
        }
        return new CounterResult(sum, clients * each, last[0], lat.pct(50), lat.pct(99), acts);
    }

    // ------------------------------------------------------------------ cenário 2: reentrância
    record CallResult(long value, long latencyUs) {
    }

    /** A.start chama B.ping, que chama A.pong. */
    static CallResult cycle(boolean reentrantA, Runtime rt) {
        rt.define("A", reentrantA, 0, (self, ctx, msg, arg) -> {
            if (msg.equals("start")) ctx.call("B", "ping", 0, v -> ctx.reply(v));
            else ctx.reply(7);
        });
        rt.define("B", false, 0, (self, ctx, msg, arg) -> ctx.call("A", "pong", 0, v -> ctx.reply(v)));
        long[] out = {0, 0};
        rt.at(0, () -> {
            rt.trace("cliente manda A.start");
            rt.send("A", "start", 0, null, v -> {
                out[0] = v;
                out[1] = rt.now;
                rt.trace("cliente recebe " + (v == Runtime.TIMEOUT ? "TIMEOUT" : String.valueOf(v)));
            });
        });
        rt.run();
        return new CallResult(out[0], out[1]);
    }

    enum Withdraw { NON_REENTRANT, REENTRANT, REENTRANT_RESERVE }

    /** Conta com saldo; saque confere o saldo, espera a checagem de fraude e debita. */
    static void defineAccount(Runtime rt, String id, long balance, Withdraw mode, long checkUs, long[] rejected) {
        rt.define(id, mode != Withdraw.NON_REENTRANT, balance, (self, ctx, msg, amount) -> {
            if (self.state < amount) {
                rejected[0]++;
                rt.trace(id + ": saldo " + self.state + " < " + amount + ", recusa");
                ctx.reply(Runtime.REJECTED);
                return;
            }
            if (mode == Withdraw.REENTRANT_RESERVE) {
                self.state -= amount;   // reserva antes de esperar
                rt.trace(id + ": reserva " + amount + ", saldo " + self.state + ", checa fraude");
                ctx.await(checkUs, () -> ctx.reply(self.state));
            } else {
                rt.trace(id + ": saldo " + self.state + " ≥ " + amount + ", checa fraude");
                ctx.await(checkUs, () -> {
                    self.state -= amount;
                    rt.trace(id + ": debita " + amount + ", saldo " + self.state);
                    ctx.reply(self.state);
                });
            }
        });
    }

    static Runtime withdrawScript(Withdraw mode) {
        Runtime rt = new Runtime();
        rt.tracing = true;
        long[] rej = {0};
        defineAccount(rt, "Conta", 100, mode, 5_000, rej);
        for (int i = 0; i < 2; i++) {
            int c = i + 1;
            rt.at(i * 1_000L, () -> {
                rt.trace("cliente " + c + " pede saque de 80");
                rt.send("Conta", "saque", 80, null, v -> rt.trace("cliente " + c + " recebe " + (v == Runtime.REJECTED ? "recusado" : "ok, saldo " + v)));
            });
        }
        rt.run();
        return rt;
    }

    record WithdrawLoad(int accounts, int overdrawn, long minBalance, long rejected, long requests) {
    }

    /** 1000 contas com 100; cada uma recebe de 2 a 4 saques de 30 a 80 em 20 ms. */
    static WithdrawLoad withdrawLoad(Withdraw mode, long seed) {
        Runtime rt = new Runtime();
        Rng rng = new Rng(seed);
        long[] rej = {0};
        int n = 1000;
        long req = 0;
        for (int i = 0; i < n; i++) {
            String id = "conta" + i;
            defineAccount(rt, id, 100, mode, 5_000, rej);
            int k = 2 + rng.nextInt(3);
            for (int j = 0; j < k; j++) {
                long t = rng.nextInt(20_001);
                long amt = 30 + rng.nextInt(51);
                rt.at(t, () -> rt.send(id, "saque", amt, null, null));
                req++;
            }
        }
        rt.run();
        int over = 0;
        long min = Long.MAX_VALUE;
        for (Runtime.Actor a : rt.actors.values()) {
            if (a.state < 0) over++;
            min = Math.min(min, a.state);
        }
        return new WithdrawLoad(n, over, min, rej[0], req);
    }

    // ------------------------------------------------------------------ cenário 6: ator quente
    enum Hot { ONE, STATELESS_4, SHARDED_8 }

    record HotResult(long served, double throughput, long p50, long p99, int maxQueue, long extraMsgs) {
    }

    /** Chegadas de Poisson por 10 s; cada pedido custa 1 ms de CPU no ator. */
    static HotResult hot(Hot mode, double perSecond, long seed) {
        Runtime rt = new Runtime();
        Rng rng = new Rng(seed);
        int copies = switch (mode) {
            case ONE -> 1;
            case STATELESS_4 -> 4;
            case SHARDED_8 -> 8;
        };
        for (int i = 0; i < copies; i++) {
            rt.define("H" + i, false, 0, (self, ctx, msg, arg) -> {
                if (msg.equals("read")) ctx.work(50, () -> ctx.reply(self.state));
                else ctx.work(1_000, () -> {
                    self.state++;
                    ctx.reply(self.state);
                });
            });
        }
        Stats lat = new Stats();
        long horizon = 10_000_000;
        long[] done = {0, 0};
        double t = 0;
        while (true) {
            t += rng.exp(1e6 / perSecond);
            if (t >= horizon) break;
            long at = (long) t;
            int pick = mode == Hot.SHARDED_8 ? rng.nextInt(8) : -1;
            rt.at(at, () -> {
                int target = 0;
                if (mode == Hot.STATELESS_4) {
                    int best = Integer.MAX_VALUE;
                    for (int i = 0; i < 4; i++) {
                        Runtime.Actor a = rt.actors.get("H" + i);
                        int load = a.mailbox.size() + a.inFlight;
                        if (load < best) {
                            best = load;
                            target = i;
                        }
                    }
                } else if (mode == Hot.SHARDED_8) {
                    target = pick;
                }
                long t0 = rt.now;
                rt.send("H" + target, "hit", 0, null, v -> {
                    if (rt.now <= horizon) {
                        done[0]++;
                    }
                    lat.add(rt.now - t0);
                });
            });
        }
        long extra = 0;
        if (mode == Hot.SHARDED_8) {
            // agregador lê os 8 pedaços a cada 1 s
            for (long s = 1_000_000; s <= horizon; s += 1_000_000) {
                rt.at(s, () -> {
                    for (int i = 0; i < 8; i++) rt.send("H" + i, "read", 0, null, null);
                });
                extra += 8;
            }
        }
        rt.run();
        int maxQ = 0;
        for (Runtime.Actor a : rt.actors.values()) maxQ = Math.max(maxQ, a.maxMailbox);
        return new HotResult(done[0], done[0] / 10.0, lat.pct(50), lat.pct(99), maxQ, extra);
    }
}
