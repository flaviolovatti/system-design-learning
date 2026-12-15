package systemdesign.casestudies.filesync;

import static systemdesign.common.Console.title;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * Estudo de caso: sincronização de arquivos (estilo Dropbox) em 7 cenários.
 * Acompanhe a saída junto com docs/casestudies/59-file-sync.html.
 */
public class FileSyncDemo {

    static final int MIN = 2 * 1024, AVG_BITS = 13, MAX = 64 * 1024;   // CDC: 2 KB / ~8 KB / 64 KB
    static final int FIXED = 8 * 1024;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        List<long[]> edits = measureEdits();
        scenario1_estimates(edits);
        scenario2_edits(edits);
        scenario3_dedup();
        scenario4_incremental();
        scenario5_conflicts();
        scenario6_resumable();
        scenario7_priority();
    }

    // ---------- 1 ----------

    static void scenario1_estimates(List<long[]> edits) {
        double cdcBytesPerEdit = edits.stream().mapToLong(e -> e[3]).average().orElse(0);
        title("Cenário 1 — Estimativas (premissas declaradas, não medidas)");
        long users = 100_000_000L, active = users / 5, filesPerUser = 3_000, avgFile = 300 * 1024, editsPerActive = 10;
        double logicalPB = users * filesPerUser * (double) avgFile / 1e15;
        double wholeTBday = active * editsPerActive * (double) avgFile / 1e12;
        System.out.println("  premissas: 100 mi de usuários, 20% ativos por dia, 3.000 arquivos de 300 KB por usuário, 10 edições por ativo/dia");
        System.out.printf("  dados guardados: %.0f PB (antes de deduplicar)%n", logicalPB);
        System.out.printf("  metadados: %,d entradas de arquivo (~%.0f TB a 200 bytes cada)%n", users * filesPerUser, users * filesPerUser * 200 / 1e12);
        System.out.printf("  upload por dia reenviando o arquivo inteiro: %.0f TB (%.1f GB/s)%n", wholeTBday, wholeTBday * 1e12 / 86_400 / 1e9);
        double cdcTBday = active * editsPerActive * Math.min(cdcBytesPerEdit, avgFile) / 1e12;
        System.out.printf("  enviando só os chunks novos (%.1f KB por edição, média medida no cenário 2): %.1f TB/dia (%.0f× menos)%n",
                cdcBytesPerEdit / 1024, cdcTBday, wholeTBday / cdcTBday);
        System.out.printf("  commits de metadados: %,d/dia (~%,d/s)%n", active * editsPerActive, active * editsPerActive / 86_400);
        System.out.println("  » O gargalo não é guardar bytes: é não reenviá-los. E o serviço de metadados recebe milhares de commits por segundo.");
    }

    // ---------- 2 ----------

    record Edit(String name, byte[] after) {
    }

    static final String[] EDIT_NAMES = {"insere 1 byte no início", "troca 100 bytes no meio", "acrescenta 1 KB no fim", "apaga 4 KB no meio"};

    /** Para cada edição: {tamanho depois, inteiro, fixo, cdc} em bytes. */
    static List<long[]> measureEdits() {
        byte[] base = text(10 * 1024 * 1024, 1);
        List<Edit> edits = List.of(
                new Edit(EDIT_NAMES[0], splice(base, 0, 0, "X".getBytes(StandardCharsets.UTF_8))),
                new Edit(EDIT_NAMES[1], replace(base, base.length / 2, 100)),
                new Edit(EDIT_NAMES[2], splice(base, base.length, 0, text(1024, 2))),
                new Edit(EDIT_NAMES[3], splice(base, base.length / 3, 4096, new byte[0])));
        List<long[]> out = new ArrayList<>();
        for (Edit e : edits) {
            long fixed = changedBytes(base, e.after(), Chunker.fixed(base, FIXED), Chunker.fixed(e.after(), FIXED));
            long cdc = changedBytes(base, e.after(), Chunker.cdc(base, MIN, AVG_BITS, MAX), Chunker.cdc(e.after(), MIN, AVG_BITS, MAX));
            out.add(new long[]{e.after().length, e.after().length, fixed, cdc});
        }
        return out;
    }

    static void scenario2_edits(List<long[]> edits) {
        title("Cenário 2 — Uma edição num arquivo de 10 MB: quanto vai pela rede?");
        System.out.printf("  %-26s %12s %16s %16s%n", "", "inteiro", "fixo de 8 KB", "CDC ~8 KB");
        for (int i = 0; i < edits.size(); i++) {
            long[] e = edits.get(i);
            System.out.printf("  %-26s %12s %16s %16s%n", EDIT_NAMES[i], kb(e[1]), kb(e[2]), kb(e[3]));
        }
        byte[] base = text(10 * 1024 * 1024, 1);
        List<int[]> b = Chunker.cdc(base, MIN, AVG_BITS, MAX);
        int mn = Integer.MAX_VALUE, mx = 0;
        for (int[] c : b) { mn = Math.min(mn, c[1] - c[0]); mx = Math.max(mx, c[1] - c[0]); }
        System.out.printf("  CDC cortou o arquivo em %,d chunks: média %s, menor %s, maior %s%n", b.size(), kb(base.length / b.size()), kb(mn), kb(mx));
        System.out.println("  » Com tamanho fixo, inserir ou apagar desloca tudo o que vem depois: o resto do arquivo vai de novo.");
        System.out.println("  » Com CDC, as fronteiras dependem só dos bytes ao redor e se realinham logo depois da edição.");
        System.out.println("  » Numa troca no lugar ou no fim, o fixo ganha por pouco: o CDC reenvia 1 ou 2 chunks inteiros (média de 10 KB).");
    }

    /** Bytes dos chunks novos que o servidor ainda não tem (ele já tem todos os da versão anterior). */
    static long changedBytes(byte[] before, byte[] after, List<int[]> bBefore, List<int[]> bAfter) {
        Set<String> known = new HashSet<>(ChunkStore.hashes(before, bBefore));
        List<String> hAfter = ChunkStore.hashes(after, bAfter);
        long sent = 0;
        Set<String> sentNow = new HashSet<>();
        for (int i = 0; i < bAfter.size(); i++) {
            if (!known.contains(hAfter.get(i)) && sentNow.add(hAfter.get(i))) sent += bAfter.get(i)[1] - bAfter.get(i)[0];
        }
        return sent;
    }

    // ---------- 3 ----------

    static void scenario3_dedup() {
        title("Cenário 3 — Deduplicação: versões de um arquivo e arquivos de muita gente");
        Random rnd = new Random(3);
        byte[] doc = text(2 * 1024 * 1024, 3);
        ChunkStore fixedStore = new ChunkStore(), cdcStore = new ChunkStore();
        for (int v = 0; v < 30; v++) {
            if (v > 0) doc = randomEdit(doc, rnd);
            fixedStore.put(doc, Chunker.fixed(doc, FIXED), ChunkStore.hashes(doc, Chunker.fixed(doc, FIXED)));
            List<int[]> c = Chunker.cdc(doc, MIN, AVG_BITS, MAX);
            cdcStore.put(doc, c, ChunkStore.hashes(doc, c));
        }
        System.out.println("  30 versões de um documento de 2 MB, cada uma com 1 a 3 edições pequenas em lugares aleatórios:");
        System.out.printf("  %-14s %14s %14s %12s%n", "", "lógico", "físico", "economia");
        System.out.printf("  %-14s %14s %14s %11.1f%%%n", "fixo de 8 KB", mb(fixedStore.logicalBytes), mb(fixedStore.physicalBytes), 100 - 100.0 * fixedStore.physicalBytes / fixedStore.logicalBytes);
        System.out.printf("  %-14s %14s %14s %11.1f%%%n", "CDC ~8 KB", mb(cdcStore.logicalBytes), mb(cdcStore.physicalBytes), 100 - 100.0 * cdcStore.physicalBytes / cdcStore.logicalBytes);

        ChunkStore shared = new ChunkStore();
        byte[] manual = text(5 * 1024 * 1024, 77);
        byte[][] common = {text(3 * 1024 * 1024, 78), text(1024 * 1024, 79), text(4 * 1024 * 1024, 80)};
        long uploadsSkipped = 0;
        for (int u = 0; u < 1000; u++) {
            List<byte[]> files = new ArrayList<>();
            files.add(text(256 * 1024, 1000 + u));                       // arquivo só dele
            if (u % 10 < 4) files.add(manual);                            // 40% têm o mesmo manual
            files.add(common[u % 3]);                                     // anexos que circulam
            for (byte[] f : files) {
                List<int[]> c = Chunker.cdc(f, MIN, AVG_BITS, MAX);
                long sent = shared.put(f, c, ChunkStore.hashes(f, c));
                if (sent == 0) uploadsSkipped++;
            }
        }
        System.out.println("  1.000 usuários: cada um com um arquivo só dele, 40% com o mesmo manual de 5 MB, e um de 3 anexos comuns:");
        System.out.printf("    lógico %s · físico %s (economia de %.1f%%) · %,d uploads nem saíram do cliente%n",
                mb(shared.logicalBytes), mb(shared.physicalBytes), 100 - 100.0 * shared.physicalBytes / shared.logicalBytes, uploadsSkipped);
        System.out.println("  » Dedup entre usuários tem um custo de privacidade: dá para descobrir se alguém já tem um arquivo pelo upload que");
        System.out.println("    não aconteceu. Por isso muitos serviços deduplicam só dentro da conta, ou com criptografia convergente controlada.");
    }

    // ---------- 4 ----------

    static void scenario4_incremental() {
        title("Cenário 4 — Sincronização incremental: cursor no journal e notificação");
        MetadataServer meta = new MetadataServer();
        Random rnd = new Random(4);
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 10_000; i++) ids.add(meta.create("/docs/arquivo-" + i + ".txt", List.of("h" + i)));
        long cursor = meta.cursor();
        Set<Long> touched = new HashSet<>();
        for (int i = 0; i < 37; i++) {
            long id = ids.get(rnd.nextInt(ids.size()));
            MetadataServer.Entry e = meta.files.get(id);
            meta.commit(id, e.version(), e.path(), List.of("h" + id + "v" + (e.version() + 1)));
            touched.add(id);
        }
        List<MetadataServer.Change> delta = meta.changesSince(cursor);
        System.out.printf("  conta com 10.000 arquivos; o notebook ficou offline enquanto o celular fez %d edições (%d arquivos)%n", delta.size(), touched.size());
        System.out.printf("  ao voltar: listar tudo = 10.000 entradas · perguntar \"o que mudou desde %,d\" = %d entradas%n", cursor, delta.size());

        int clients = 1_000;
        double hours = 1, changesPerClientHour = 6;   // uma mudança a cada ~10 min em média
        Random r = new Random(5);
        long pollReq = 0, pollEmpty = 0, lpReq = 0;
        double pollDelay = 0, lpDelay = 0;
        int changes = 0;
        for (int c = 0; c < clients; c++) {
            double t = 0;
            List<Double> times = new ArrayList<>();
            while ((t += -Math.log(1 - r.nextDouble()) / changesPerClientHour * 3600) < hours * 3600) times.add(t);
            changes += times.size();
            // polling a cada 30 s
            int idx = 0;
            for (double p = 30; p <= hours * 3600; p += 30) {
                pollReq++;
                int got = 0;
                while (idx < times.size() && times.get(idx) <= p) { pollDelay += p - times.get(idx); idx++; got++; }
                if (got == 0) pollEmpty++;
            }
            // long polling: a requisição fica aberta até uma mudança ou 60 s
            double now = 0;
            int j = 0;
            while (now < hours * 3600) {
                lpReq++;
                double next = j < times.size() ? times.get(j) : Double.MAX_VALUE;
                if (next <= now + 60) { lpDelay += 0.05; now = next; j++; } else now += 60;
            }
        }
        System.out.printf("  1.000 clientes por 1 hora, %,d mudanças:%n", changes);
        System.out.printf("    polling a cada 30 s: %,d requisições (%.1f%% vazias), atraso médio %.1f s%n", pollReq, 100.0 * pollEmpty / pollReq, pollDelay / changes);
        System.out.printf("    long polling (60 s): %,d requisições, atraso médio %.2f s (premissa: 50 ms de rede)%n", lpReq, lpDelay / changes);
        System.out.println("  » O cursor faz a sincronização custar o tamanho da mudança, não o tamanho da conta.");
        System.out.println("  » A notificação diz só \"mudou algo\"; o cliente então pede as mudanças desde o cursor (exemplos 34 e 38).");
    }

    // ---------- 5 ----------

    static void scenario5_conflicts() {
        title("Cenário 5 — Conflitos: dois clientes editam offline");
        System.out.printf("  %-34s %14s %18s%n", "", "edições perdidas", "cópias de conflito");
        for (boolean check : new boolean[]{false, true}) {
            int lost = 0, copies = 0, trials = 200;
            Random rnd = new Random(6);
            for (int t = 0; t < trials; t++) {
                MetadataServer meta = new MetadataServer();
                meta.checkBaseVersion = check;
                List<Long> ids = new ArrayList<>();
                for (int i = 0; i < 100; i++) ids.add(meta.create("/f" + i, List.of("v0-" + i)));
                Set<Long> a = pick(ids, 10, rnd), b = pick(ids, 10, rnd);
                for (long id : a) meta.commit(id, 1, "/f" + id, List.of("A-" + id));             // A sincroniza primeiro
                for (long id : b) {
                    if (meta.commit(id, 1, "/f" + id, List.of("B-" + id)) == MetadataServer.Result.CONFLICT) {
                        meta.create("/f" + id + " (cópia de conflito de B)", List.of("B-" + id));
                        copies++;
                    } else if (a.contains(id)) lost++;                                           // B sobrescreveu A
                }
            }
            System.out.printf("  %-34s %14d %18d%n", check ? "commit condicional (versão base)" : "último a chegar ganha", lost, copies);
        }
        System.out.println("  (200 rodadas; 100 arquivos; cada cliente edita 10 ao acaso)");
        int n = 100, pathOutside = 0, idMerged = 0, idCopies = 0, idOutside = 0;
        Random rr = new Random(8);
        for (int i = 0; i < n; i++) {
            boolean aAlsoEdits = rr.nextInt(10) < 3;                                            // em 30% A renomeia E edita
            // (a) identidade por caminho: o servidor só conhece caminhos; renomear = apagar o antigo e criar o novo
            java.util.Map<String, String> byPath = new java.util.HashMap<>();
            byPath.put("/relatorio.txt", "v1");
            byPath.remove("/relatorio.txt");
            byPath.put("/relatorio-final.txt", aAlsoEdits ? "v1+A" : "v1");                   // A sincroniza primeiro
            byPath.put("/relatorio.txt", "v1+B");                                               // B grava no caminho que conhecia
            if (!byPath.get("/relatorio-final.txt").contains("B")) pathOutside++;
            // (b) identidade por id: o commit de B falha (versão mudou); o cliente olha o que mudou e decide
            MetadataServer meta = new MetadataServer();
            long id = meta.create("/relatorio.txt", List.of("v1"));
            meta.commit(id, 1, "/relatorio-final.txt", List.of(aAlsoEdits ? "v1+A" : "v1"));
            if (meta.commit(id, 1, "/relatorio.txt", List.of("v1+B")) == MetadataServer.Result.CONFLICT) {
                MetadataServer.Entry cur = meta.files.get(id);
                if (cur.chunks().equals(List.of("v1"))) {                                       // A só mudou o nome: rebaseia
                    meta.commit(id, cur.version(), cur.path(), List.of("v1+B"));
                    idMerged++;
                } else {                                                                       // conteúdo mudou dos dois lados
                    meta.create(cur.path() + " (cópia de conflito de B)", List.of("v1+B"));
                    idCopies++;
                }
            }
            MetadataServer.Entry fin = meta.files.get(id);
            boolean bEditVisible = fin.chunks().get(0).contains("B") || meta.byPath(fin.path() + " (cópia de conflito de B)") != null;
            if (!bEditVisible) idOutside++;
        }
        System.out.printf("  rename × edição concorrentes (%d casos; em 30%% o rename veio com edição):%n", n);
        System.out.printf("    por caminho: a edição de B fica fora do arquivo renomeado em %d (recria o nome antigo)%n", pathOutside);
        System.out.printf("    por id: %d juntados sozinhos (só o nome mudou), %d cópias de conflito, %d edições fora do lugar%n", idMerged, idCopies, idOutside);
        System.out.println("  » Sem a versão base, o servidor aceita as duas escritas e uma some em silêncio.");
        System.out.println("  » Com ela, o segundo descobre o conflito e o cliente salva uma cópia: ninguém perde trabalho; uma pessoa decide.");
        System.out.println("  » Rename e edição mexem em campos diferentes do mesmo id: dá para juntar sem conflito.");
    }

    // ---------- 6 ----------

    static void scenario6_resumable() {
        title("Cenário 6 — Upload de 2 GB numa conexão que cai (10 MB/s, queda a cada ~300 MB em média)");
        double size = 2048, rate = 10, meanBetweenDrops = 300, chunk = 8;
        System.out.printf("  %-30s %14s %14s %10s%n", "", "MB enviados", "tempo", "tentativas");
        for (boolean resumable : new boolean[]{false, true}) {
            Random rnd = new Random(7);
            double sent = 0, done = 0, t = 0;
            int attempts = 0;
            while (done < size && attempts < 100_000) {
                attempts++;
                double until = -Math.log(1 - rnd.nextDouble()) * meanBetweenDrops;   // MB até a próxima queda
                double remaining = size - done;
                if (until >= remaining) { sent += remaining; t += remaining / rate; done = size; break; }
                sent += until;
                t += until / rate + 2;                                               // 2 s para reconectar
                done = resumable ? Math.floor((done + until) / chunk) * chunk : 0;   // retoma do último chunk confirmado
            }
            System.out.printf("  %-30s %14s %14s %10s%n", resumable ? "retomável (chunks de 8 MB)" : "recomeça do zero",
                    String.format("%,.0f", sent), done >= size ? String.format("%.1f min", t / 60) : "não terminou", String.format("%,d", attempts));
        }
        System.out.printf("  chance de 2 GB passarem sem nenhuma queda: %.2f%%%n", 100 * Math.exp(-size / meanBetweenDrops));
        System.out.println("  » Cada chunk confirmado é um ponto de retomada. É o upload multipart do object storage (exemplo 58).");
    }

    // ---------- 7 ----------

    static void scenario7_priority() {
        title("Cenário 7 — Banda e prioridade: um vídeo de 2 GB e 50 documentos de 200 KB na mesma fila (10 MB/s, cálculo)");
        double video = 2048, docSize = 0.2, rate = 10;
        double fifoDocs = (video + 50 * docSize) / rate, smallFirst = 50 * docSize / rate;
        System.out.printf("  em ordem de chegada (vídeo primeiro): documentos sincronizados em %.0f s%n", fifoDocs);
        System.out.printf("  pequenos primeiro: documentos em %.1f s; o vídeo termina em %.0f s, os mesmos de antes%n", smallFirst, (video + 50 * docSize) / rate);
        System.out.println("  » A pessoa espera o documento que acabou de salvar, não o vídeo. E limitar a banda evita derrubar a rede de casa.");
    }

    // ---------- helpers ----------

    static final String[] WORDS = ("relatório projeto reunião cliente contrato prazo orçamento equipe resultado análise proposta "
            + "versão revisão entrega dados planilha apresentação objetivo meta trimestre venda custo receita mercado "
            + "produto serviço suporte cadastro sistema arquivo pasta documento texto tabela gráfico resumo conclusão").split(" ");

    /** Texto pseudoaleatório determinístico com {@code size} bytes. */
    static byte[] text(int size, long seed) {
        Random rnd = new Random(seed);
        StringBuilder sb = new StringBuilder(size + 32);
        while (sb.length() < size) {
            sb.append(WORDS[rnd.nextInt(WORDS.length)]);
            sb.append(rnd.nextInt(12) == 0 ? ".\n" : " ");
            if (rnd.nextInt(25) == 0) sb.append(rnd.nextInt(100_000)).append(' ');
        }
        byte[] b = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[size];
        System.arraycopy(b, 0, out, 0, size);
        return out;
    }

    static byte[] splice(byte[] data, int at, int remove, byte[] insert) {
        byte[] out = new byte[data.length - remove + insert.length];
        System.arraycopy(data, 0, out, 0, at);
        System.arraycopy(insert, 0, out, at, insert.length);
        System.arraycopy(data, at + remove, out, at + insert.length, data.length - at - remove);
        return out;
    }

    static byte[] replace(byte[] data, int at, int len) {
        byte[] out = data.clone();
        byte[] repl = text(len, 99);
        System.arraycopy(repl, 0, out, at, len);
        return out;
    }

    static byte[] randomEdit(byte[] doc, Random rnd) {
        int edits = 1 + rnd.nextInt(3);
        for (int i = 0; i < edits; i++) {
            int at = rnd.nextInt(doc.length - 200);
            switch (rnd.nextInt(3)) {
                case 0 -> doc = splice(doc, at, 0, text(20 + rnd.nextInt(200), rnd.nextLong()));
                case 1 -> doc = splice(doc, at, 20 + rnd.nextInt(150), new byte[0]);
                default -> doc = splice(doc, at, 50, text(50, rnd.nextLong()));
            }
        }
        return doc;
    }

    static Set<Long> pick(List<Long> ids, int k, Random rnd) {
        Set<Long> s = new HashSet<>();
        while (s.size() < k) s.add(ids.get(rnd.nextInt(ids.size())));
        return s;
    }

    static String kb(long bytes) {
        return bytes >= 1024 * 1024 ? String.format("%.2f MB", bytes / 1048576.0) : String.format("%.1f KB", bytes / 1024.0);
    }

    static String mb(long bytes) {
        return String.format("%.1f MB", bytes / 1048576.0);
    }
}
