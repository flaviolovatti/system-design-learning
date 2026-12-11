package systemdesign.casestudies.chat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * O núcleo do chat: servidores de conexão, registro de sessões, pub/sub entre servidores,
 * armazenamento por conversa e clientes que confirmam (ack), deduplicam e reordenam.
 *
 * Caminho de uma mensagem:
 *   1. o cliente manda pela conexão aberta (WebSocket) ao SEU servidor de conexão;
 *   2. o servidor dá um número de sequência na conversa e grava (estado "enviado");
 *   3. consulta o REGISTRO DE SESSÕES (usuário → servidor) para cada membro;
 *   4. publica no canal do servidor de cada destinatário (pub/sub); quem está offline recebe push;
 *   5. o servidor do destinatário entrega pela conexão e reenvia até o cliente confirmar ("entregue");
 *   6. o cliente mostra em ordem de sequência, ignora duplicatas pelo id e avisa quando leu ("lido").
 *
 * A rede até o celular perde mensagens e acks ({@code linkLoss}): a entrega é pelo menos uma vez,
 * e a deduplicação no cliente transforma isso em "exatamente uma vez na tela" (como no exemplo 14).
 */
final class ChatSystem {

    record Message(String id, String conv, long seq, String from, String text, double sentAt) {
    }

    /** Um aparelho conectado (ou não). */
    final class Client {
        final String user;
        boolean online;
        int server = -1;
        boolean viewing = true;
        boolean dedupe = true;
        boolean reorder = true;
        final Map<String, Long> contiguous = new HashMap<>();          // conv → maior seq recebida sem buracos
        final Set<String> seen = new HashSet<>();
        final Map<String, TreeMap<Long, Message>> buffer = new HashMap<>();
        final Map<String, Long> maxShown = new HashMap<>();
        final List<Message> shown = new ArrayList<>();
        long duplicatesIgnored, duplicatesShown, outOfOrderShown;

        Client(String user) {
            this.user = user;
        }

        void receive(Message m) {
            boolean dup = seen.contains(m.id());
            if (dup && dedupe) {
                duplicatesIgnored++;
                ack(this, m);
                return;
            }
            seen.add(m.id());
            if (!dup) advanceContiguous(m);
            if (reorder) {
                buffer.computeIfAbsent(m.conv(), k -> new TreeMap<>()).put(m.seq(), m);
                TreeMap<Long, Message> b = buffer.get(m.conv());
                long next = maxShown.getOrDefault(m.conv(), 0L) + 1;
                while (b.containsKey(next)) {
                    show(b.remove(next));
                    next++;
                }
            } else {
                if (dup) duplicatesShown++;
                if (m.seq() < maxShown.getOrDefault(m.conv(), 0L)) outOfOrderShown++;
                show(m);
            }
            ack(this, m);
        }

        private void advanceContiguous(Message m) {
            long c = contiguous.getOrDefault(m.conv(), 0L);
            TreeMap<Long, Boolean> got = gotSeqs.computeIfAbsent(m.conv(), k -> new TreeMap<>());
            got.put(m.seq(), true);
            while (got.containsKey(c + 1)) c++;
            contiguous.put(m.conv(), c);
        }

        private final Map<String, TreeMap<Long, Boolean>> gotSeqs = new HashMap<>();

        private void show(Message m) {
            shown.add(m);
            maxShown.merge(m.conv(), m.seq(), Math::max);
            firstShownAt.putIfAbsent(m.id() + "@" + user, sim.now);
            if (viewing) read.add(m.id() + "@" + user);
        }
    }

    final Sim sim;
    final int servers;
    final Map<String, Integer> registry = new HashMap<>();                 // sessões: usuário → servidor
    final Map<String, Client> clients = new LinkedHashMap<>();
    final Map<String, List<String>> members = new HashMap<>();
    final Map<String, List<Message>> store = new HashMap<>();
    private final Map<String, Long> nextSeq = new HashMap<>();
    private final Map<String, Map<String, Message>> unacked = new HashMap<>();   // usuário → id → msg
    final Map<String, Double> firstShownAt = new HashMap<>();
    final Set<String> delivered = new HashSet<>();
    final Set<String> read = new HashSet<>();
    double linkLoss;
    double resendMs = 1000;
    boolean fanoutPerServer;
    boolean useRegistry = true;
    long interServer, linkSends, resends, pushes, storeWrites;

    ChatSystem(Sim sim, int servers) {
        this.sim = sim;
        this.servers = servers;
    }

    Client client(String user) {
        return clients.computeIfAbsent(user, Client::new);
    }

    void conversation(String conv, List<String> users) {
        members.put(conv, new ArrayList<>(users));
        users.forEach(this::client);
    }

    /** Abre a conexão e sincroniza: pede tudo depois da última sequência que já tem, por conversa. */
    void connect(String user, int server) {
        Client c = client(user);
        c.online = true;
        c.server = server;
        registry.put(user, server);
        for (Map.Entry<String, List<String>> e : members.entrySet()) {
            if (!e.getValue().contains(user)) continue;
            long have = c.contiguous.getOrDefault(e.getKey(), 0L);
            for (Message m : store.getOrDefault(e.getKey(), List.of())) {
                if (m.seq() > have && !m.from().equals(user)) deliver(c, m);
            }
        }
    }

    void disconnect(String user) {
        Client c = client(user);
        c.online = false;
        registry.remove(user);
    }

    /** Envio: sequência na conversa, grava uma vez, distribui aos membros. */
    Message send(String from, String conv, String text) {
        long seq = nextSeq.merge(conv, 1L, Long::sum);
        Message m = new Message(conv + "#" + seq, conv, seq, from, text, sim.now);
        store.computeIfAbsent(conv, k -> new ArrayList<>()).add(m);
        storeWrites++;
        int origin = registry.getOrDefault(from, 0);
        List<String> targets = members.get(conv).stream().filter(u -> !u.equals(from)).toList();
        if (fanoutPerServer) {
            Set<Integer> remote = new HashSet<>();
            for (String u : targets) {
                Integer s = registry.get(u);
                if (s == null) { pushes++; continue; }
                if (s != origin) remote.add(s);
            }
            interServer += remote.size();                       // 1 publicação por servidor com membros
        } else if (useRegistry) {
            for (String u : targets) {
                Integer s = registry.get(u);
                if (s == null) { pushes++; continue; }
                if (s != origin) interServer++;                 // 1 publicação por membro remoto
            }
        } else {
            interServer += servers - 1;                         // sem registro: avisa todos os servidores
            for (String u : targets) if (!registry.containsKey(u)) pushes++;
        }
        for (String u : targets) {
            Client c = clients.get(u);
            if (c.online) deliver(c, m);
        }
        return m;
    }

    private void deliver(Client c, Message m) {
        unacked.computeIfAbsent(c.user, k -> new HashMap<>()).put(m.id(), m);
        transmit(c, m);
    }

    private void transmit(Client c, Message m) {
        if (!c.online) return;
        linkSends++;
        if (sim.rng.nextDouble() >= linkLoss) {
            double lat = 30 + sim.rng.nextDouble() * 120;
            sim.after(lat, () -> { if (c.online) c.receive(m); });
        }
        sim.after(resendMs, () -> {
            Map<String, Message> pending = unacked.get(c.user);
            if (c.online && pending != null && pending.containsKey(m.id())) {
                resends++;
                transmit(c, m);
            }
        });
    }

    private void ack(Client c, Message m) {
        if (sim.rng.nextDouble() < linkLoss) return;            // o ack também se perde
        double lat = 30 + sim.rng.nextDouble() * 120;
        sim.after(lat, () -> {
            Map<String, Message> pending = unacked.get(c.user);
            if (pending != null) pending.remove(m.id());
            delivered.add(m.id() + "@" + c.user);
        });
    }

    List<Double> deliveryLatencies() {
        List<Double> out = new ArrayList<>();
        for (List<Message> conv : store.values()) {
            for (Message m : conv) {
                for (String u : members.get(m.conv())) {
                    Double t = firstShownAt.get(m.id() + "@" + u);
                    if (t != null) out.add(t - m.sentAt());
                }
            }
        }
        out.sort(Double::compare);
        return out;
    }
}
