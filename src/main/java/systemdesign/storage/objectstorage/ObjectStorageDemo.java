package systemdesign.storage.objectstorage;

import static systemdesign.common.Console.title;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * Demo de object storage (estilo S3) em 8 cenários.
 * Acompanhe a saída junto com docs/storage/58-object-storage.html.
 */
public class ObjectStorageDemo {

    static final int KB = 1024, MB = 1024 * 1024;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_atomicPut();
        scenario2_multipart();
        scenario3_versions();
        scenario4_garbageCollection();
        scenario5_dedup();
        scenario6_list();
        scenario7_hotPrefixes();
        scenario8_smallObjects();
    }

    /** PUT, GET e por que um leitor nunca vê o objeto pela metade. */
    static void scenario1_atomicPut() {
        title("Cenário 1 — PUT e GET: chunks primeiro, metadado por último");
        ObjectStore s = ObjectStore.simple(MB);
        byte[] foto = bytes(3_500_000, 1);
        String v = s.put("fotos", "2026/praia.jpg", foto);
        MetadataService.Version meta = s.meta.latest("fotos/2026/praia.jpg");
        System.out.printf("  PUT fotos/2026/praia.jpg (%s) → %d chunks de até 1 MB: %s%n", mb(foto.length), meta.chunks().size(), meta.chunks());
        System.out.printf("  metadado: versão %s · tamanho %,d · etag %s…%n", v, meta.size(), meta.etag().substring(0, 12));
        System.out.printf("  GET devolve os mesmos bytes: %s%n", Arrays.equals(foto, s.get("fotos", "2026/praia.jpg")) ? "sim" : "NÃO");

        // leitor concorrente durante uma sobrescrita, chunk a chunk
        int chunk = 64 * KB, n = 16;
        byte[] v1 = bytes(n * chunk, 2), v2 = bytes(n * chunk, 3);
        ObjectStore os = ObjectStore.simple(chunk);
        os.put("docs", "relatorio.pdf", v1);
        ObjectStore.StreamingPut w = os.startPut("docs", "relatorio.pdf", v2);
        int sawOld = 0, sawNew = 0, sawMixed = 0;
        byte[] inPlace = v1.clone();                          // o "arquivo" sobrescrito no lugar, para comparar
        int ipOld = 0, ipNew = 0, ipMixed = 0;
        for (int step = 0; step <= n; step++) {
            byte[] r = os.get("docs", "relatorio.pdf");
            if (Arrays.equals(r, v1)) sawOld++; else if (Arrays.equals(r, v2)) sawNew++; else sawMixed++;
            if (Arrays.equals(inPlace, v1)) ipOld++; else if (Arrays.equals(inPlace, v2)) ipNew++; else ipMixed++;
            w.step();
            if (step < n) System.arraycopy(v2, step * chunk, inPlace, step * chunk, chunk);
        }
        byte[] r = os.get("docs", "relatorio.pdf");
        if (Arrays.equals(r, v2)) sawNew++;
        if (Arrays.equals(inPlace, v2)) ipNew++;
        System.out.println();
        System.out.printf("  sobrescrita de 1 MB em %d chunks, com um GET entre cada passo (%d leituras):%n", n, n + 2);
        System.out.printf("    %-36s versão antiga %2d · nova %2d · misturada %2d%n", "object store (commit do metadado):", sawOld, sawNew, sawMixed);
        System.out.printf("    %-36s versão antiga %2d · nova %2d · misturada %2d%n", "arquivo sobrescrito no lugar:", ipOld, ipNew, ipMixed);
        System.out.println("  » Os chunks novos ficam invisíveis até o metadado mudar. Quem lê vê a versão inteira de antes ou a de depois.");
    }

    /** Objeto grande: um PUT só × multipart com partes em paralelo. */
    static void scenario2_multipart() {
        title("Cenário 2 — Upload multipart: objeto de 5 GB (modelo: 50 MB/s por conexão, enlace de 400 MB/s, 0,05 s por requisição)");
        long size = 5_000_000_000L;                           // 5 GB (decimais)
        System.out.printf("  %-34s %12s %12s %10s %10s %10s%n", "", "enviado/obj", "p99", "tempo", "p99", "requisições");
        for (double meanGB : new double[]{20, 5, 2}) {
            double mean = meanGB * 1e9;
            System.out.printf("  falhas de rede a cada %s GB, em média:%n", fmt(meanGB, 0));
            TransferSim.Result one = TransferSim.singlePut(size, 50, mean, 0.05, 2000, 1);
            row("PUT numa peça só", one);
            for (long part : new long[]{8_000_000L, 100_000_000L, 1_000_000_000L}) {
                TransferSim.Result mp = TransferSim.multipart(size, part, 8, 50, 400, mean, 0.05, 2000, 2);
                row("multipart, partes de " + (part >= 1_000_000_000L ? (part / 1_000_000_000L) + " GB" : (part / 1_000_000) + " MB") + ", 8 em paralelo", mp);
            }
        }
        System.out.println("  enviado/obj = bytes que saíram do cliente ÷ tamanho do objeto (1,00 = nada reenviado)");

        // multipart de verdade, com bytes: 8 partes de 512 KB, a parte 3 cai e é reenviada
        ObjectStore s = ObjectStore.simple(128 * KB);
        byte[] video = bytes(8 * 512 * KB, 7);
        String up = s.initiateMultipart("videos", "aula.mp4");
        for (int p = 1; p <= 8; p++) {
            byte[] part = Arrays.copyOfRange(video, (p - 1) * 512 * KB, p * 512 * KB);
            if (p == 3) s.uploadPart(up, p, Arrays.copyOf(part, 200 * KB));   // chegou truncada: a conexão caiu
            s.uploadPart(up, p, part);                                        // reenvia só essa parte
        }
        boolean visibleBefore = s.get("videos", "aula.mp4") != null;
        String etag = s.completeMultipart(up);
        System.out.println();
        System.out.printf("  multipart de verdade: 8 partes de 512 KB, a parte 3 chegou truncada e foi reenviada%n");
        System.out.printf("    objeto visível antes do complete: %s · depois: GET igual ao original: %s%n", visibleBefore ? "sim" : "não",
                Arrays.equals(video, s.get("videos", "aula.mp4")) ? "sim" : "NÃO");
        System.out.printf("    ETag: %s (md5 dos md5s das partes + \"-8\", como o S3)%n", etag);
        System.out.printf("    chunks da tentativa truncada que viraram lixo: %d%n", GarbageCollector.orphans(s));
        System.out.println("  » Com falhas raras, os dois enviam ~1×. Com falhas frequentes, o PUT único reenvia gigabytes; o multipart reenvia uma parte.");
        System.out.println("  » E em paralelo: 8 conexões de 50 MB/s enchem o enlace; uma conexão só fica em 50 MB/s.");
    }

    /** Versionamento: sobrescrever e apagar não destroem nada; o espaço só volta com lifecycle + GC. */
    static void scenario3_versions() {
        title("Cenário 3 — Versões e delete marker (bucket versionado)");
        ObjectStore s = new ObjectStore(new ChunkStore(true), new MetadataService(MetadataService.Partitioning.HASH, 8), 256 * KB, true, false, false);
        String v1 = s.put("contratos", "acme.pdf", bytes(MB, 11));
        String v2 = s.put("contratos", "acme.pdf", bytes(MB, 12));
        String v3 = s.put("contratos", "acme.pdf", bytes(MB, 13));
        s.delete("contratos", "acme.pdf");
        System.out.printf("  PUT v1, PUT v2, PUT v3 (1 MB cada), DELETE%n");
        System.out.printf("  GET acme.pdf → %s · GET ?versionId=%s → %s%n", s.get("contratos", "acme.pdf") == null ? "404" : "200",
                v2, s.get("contratos", "acme.pdf", v2) != null ? "200 (versão 2 inteira)" : "404");
        System.out.printf("  LIST contratos/ → %s · versões guardadas: %d (3 objetos + 1 delete marker)%n",
                s.meta.list("contratos", "", null, null, 1000).keys(), s.meta.versions("contratos/acme.pdf").size());
        System.out.printf("  espaço em disco: %s para um objeto \"apagado\"%n", mb(s.chunks.physicalBytes()));
        List<MetadataService.Version> gone = s.meta.expireNoncurrent("contratos/acme.pdf", 1);
        GarbageCollector.Result gc = GarbageCollector.markAndSweep(s, 0);
        System.out.printf("  lifecycle \"manter 1 versão antiga\": expirou %d versões; o GC apagou %d chunks → %s em disco%n",
                gone.size(), gc.swept(), mb(s.chunks.physicalBytes()));
        System.out.printf("  (ids das versões: %s, %s, %s)%n", v1, v2, v3);
        System.out.println("  » Num bucket versionado, DELETE só esconde. Recuperar de um delete acidental é possível; o espaço continua pago até a regra de lifecycle.");
    }

    /** Chunks órfãos: contagem de referências × mark-and-sweep, com processos caindo no meio. */
    static void scenario4_garbageCollection() {
        title("Cenário 4 — Lixo depois de crashes: 20 mil uploads, 2 mil chaves sobrescritas, 2% caem no meio");
        System.out.printf("  %-38s %14s %14s %16s %12s%n", "", "órfãos no fim", "lixo médio", "objetos corromp.", "maior upload");
        runGc("contagem de referências", true, -1);
        runGc("mark-and-sweep sem carência", false, 0);
        runGc("mark-and-sweep, carência de 5 ticks", false, 5);
        runGc("mark-and-sweep, carência de 100 ticks", false, 100);
        System.out.println("  órfãos = chunks que nenhum metadado referencia, depois de tudo terminar · lixo médio = órfãos em disco ao longo do tempo");
        System.out.println("  » A contagem de referências nunca acha o que um processo largou antes do commit: esse lixo fica para sempre.");
        System.out.println("  » O mark-and-sweep acha tudo, mas sem carência apaga os chunks de quem ainda está enviando, e o objeto nasce corrompido.");
        System.out.println("  » A carência precisa ser maior que o upload mais longo; na prática, horas ou dias (e o S3 expira multipart abandonado por lifecycle).");
    }

    static void runGc(String label, boolean refcount, long grace) {
        ObjectStore s = new ObjectStore(new ChunkStore(false), new MetadataService(MetadataService.Partitioning.HASH, 8), 64 * KB, false, false, refcount);
        Random rnd = new Random(58);
        List<ObjectStore.StreamingPut> active = new ArrayList<>();
        Map<ObjectStore.StreamingPut, Integer> crashAt = new HashMap<>();
        int started = 0, longest = 0;
        Map<ObjectStore.StreamingPut, Integer> age = new HashMap<>();
        long orphanSum = 0, samples = 0;
        byte[] buffer = new byte[16 * 64 * KB];
        while (started < 20_000 || !active.isEmpty()) {
            s.now++;
            for (int i = 0; i < 4 && started < 20_000; i++) {
                int chunksN = 4 + rnd.nextInt(13);
                ObjectStore.StreamingPut p = s.startPut("b", "obj-" + rnd.nextInt(2_000), buffer, chunksN * 64 * KB);
                double u = rnd.nextDouble();
                if (u < 0.02) crashAt.put(p, rnd.nextInt(chunksN));                 // cai no meio, antes do commit
                else if (u < 0.03) p.crashBeforeDecrement = true;                   // cai entre o commit e o decremento
                active.add(p);
                age.put(p, 0);
                started++;
            }
            for (var it = active.iterator(); it.hasNext(); ) {
                ObjectStore.StreamingPut p = it.next();
                age.merge(p, 1, Integer::sum);
                Integer c = crashAt.get(p);
                if (c != null && p.ids.size() == c) { it.remove(); age.remove(p); crashAt.remove(p); continue; }   // processo morreu: largou o que gravou
                try {
                    if (p.step()) { it.remove(); longest = Math.max(longest, age.remove(p)); }
                } catch (ObjectStore.Crash e) {
                    it.remove();
                    age.remove(p);
                }
            }
            if (!refcount && s.now % 20 == 0) GarbageCollector.markAndSweep(s, grace);
            if (s.now % 20 == 0) { orphanSum += GarbageCollector.orphans(s); samples++; }
        }
        if (!refcount) { s.now += grace + 1; GarbageCollector.markAndSweep(s, grace); }
        int corrupt = 0;
        for (int k = 0; k < 2_000; k++) {
            try { s.get("b", "obj-" + k); } catch (ObjectStore.Corrupt e) { corrupt++; }
        }
        int orphans = GarbageCollector.orphans(s);
        System.out.printf("  %-38s %8d (%s) %14s %16d %9d ticks%n", label, orphans, mb((long) orphans * 64 * KB),
                mb(orphanSum / Math.max(1, samples) * 64 * KB), corrupt, longest);
    }

    /** Endereçamento por conteúdo: chunks iguais guardados uma vez. */
    static void scenario5_dedup() {
        title("Cenário 5 — Deduplicação por hash do conteúdo (40 usuários, chunks de 64 KB)");
        List<byte[]> common = new ArrayList<>();
        for (int i = 0; i < 30; i++) common.add(bytes(KB * (512 + 64 * (i % 8)), 1000 + i));     // instaladores, bibliotecas
        for (boolean ca : new boolean[]{false, true}) {
            ObjectStore s = new ObjectStore(new ChunkStore(false), new MetadataService(MetadataService.Partitioning.HASH, 8), 64 * KB, true, ca, false);
            Random rnd = new Random(5);
            long logical = 0;
            for (int u = 0; u < 40; u++) {
                for (int j = 0; j < 10; j++) { byte[] f = common.get(rnd.nextInt(30)); s.put("backup", "u" + u + "/sistema/" + j, f); logical += f.length; }
                for (int d = 0; d < 5; d++) {
                    byte[] doc = bytes(640 * KB, 5000 + u * 10 + d);
                    for (int ver = 0; ver < 4; ver++) {                            // cada versão acrescenta 64 KB no fim
                        byte[] cur = Arrays.copyOf(doc, doc.length + ver * 64 * KB);
                        for (int b = doc.length; b < cur.length; b++) cur[b] = (byte) (b * 31 + ver + d);
                        s.put("backup", "u" + u + "/docs/" + d, cur);
                        logical += cur.length;
                    }
                }
            }
            System.out.printf("  %-30s lógico %8s · em disco %8s (%4.1f%%) · chunks %,6d%n", ca ? "com endereçamento por conteúdo:" : "id sequencial:",
                    mb(logical), mb(s.chunks.physicalBytes()), 100.0 * s.chunks.physicalBytes() / logical, s.chunks.count());
        }
        // edição no meio: substituir × inserir
        ObjectStore s = new ObjectStore(new ChunkStore(false), new MetadataService(MetadataService.Partitioning.HASH, 8), 64 * KB, true, true, false);
        byte[] base = bytes(MB, 77);
        s.put("b", "planilha", base);
        long w0 = s.chunks.bytesWritten;
        byte[] replaced = base.clone();
        for (int i = 0; i < 10; i++) replaced[500_000 + i] ^= 0x5A;
        s.put("b", "planilha", replaced);
        long w1 = s.chunks.bytesWritten;
        byte[] inserted = new byte[base.length + 10];
        System.arraycopy(base, 0, inserted, 0, 500_000);
        System.arraycopy(base, 500_000, inserted, 500_010, base.length - 500_000);
        s.put("b", "planilha", inserted);
        long w2 = s.chunks.bytesWritten;
        System.out.printf("  arquivo de 1 MB editado no meio: trocar 10 bytes grava %s novos; INSERIR 10 bytes grava %s (tudo depois desloca)%n",
                mb(w1 - w0), mb(w2 - w1));
        // canal lateral entre clientes
        long before = s.chunks.bytesWritten;
        s.put("outro-cliente", "teste", base);
        System.out.printf("  outro cliente envia um arquivo que já existe no sistema: bytes gravados %s · \"upload instantâneo\" revela que alguém já tem o arquivo%n",
                mb(s.chunks.bytesWritten - before));
        System.out.println("  » Arquivos repetidos e versões que só crescem no fim deduplicam bem. Inserir no meio desloca os chunks fixos (o exemplo 59 resolve com chunks por conteúdo).");
        System.out.println("  » Deduplicar entre clientes diferentes vaza informação; por isso costuma ser por cliente, ou com chave de criptografia por cliente.");
    }

    /** LIST por prefixo e delimitador, paginado. */
    static void scenario6_list() {
        title("Cenário 6 — LIST: 200 mil chaves, \"pastas\" que não existem e partições consultadas");
        List<String> keys = logKeys();
        for (MetadataService.Partitioning p : MetadataService.Partitioning.values()) {
            MetadataService m = new MetadataService(p, 16);
            if (p == MetadataService.Partitioning.RANGE) m.setBoundaries(Arrays.stream(quantiles(keys, 16)).map(k -> "logs-bucket/" + k).toArray(String[]::new));
            for (String k : keys) m.commit("logs-bucket/" + k, new MetadataService.Version("v", List.of(), 1, "", false, 0), false);
            MetadataService.ListPage days = m.list("logs-bucket", "logs/2026/12/", "/", null, 1000);
            MetadataService.ListPage hours = m.list("logs-bucket", "logs/2026/12/10/", "/", null, 1000);
            int pages = 0, examined = 0;
            String token = null;
            do {
                MetadataService.ListPage pg = m.list("logs-bucket", "logs/2026/12/10/13/", null, token, 100);
                pages++;
                examined += pg.keysExamined();
                token = pg.nextToken();
            } while (token != null);
            int allPages = 0;
            token = null;
            do { MetadataService.ListPage pg = m.list("logs-bucket", "logs/", null, token, 1000); allPages++; token = pg.nextToken(); } while (token != null);
            if (p == MetadataService.Partitioning.HASH) {
                System.out.printf("  LIST logs/2026/12/ com delimitador \"/\": %d pastas %s…%n", days.commonPrefixes().size(), days.commonPrefixes().subList(0, 2));
                System.out.printf("  LIST logs/2026/12/10/ com \"/\": %d pastas (uma por hora), %d chaves examinadas para achá-las%n", hours.commonPrefixes().size(), hours.keysExamined());
                System.out.printf("  LIST logs/2026/12/10/13/ de 100 em 100: %d páginas, %d chaves · LIST logs/ inteiro de 1.000 em 1.000: %d páginas%n", pages, examined, allPages);
            }
            System.out.printf("  partições consultadas por página, metadados por %-5s logs/2026/12/10/13/ → %2d de 16 · logs/ → %2d de 16%n",
                    p == MetadataService.Partitioning.HASH ? "hash:" : "faixa:", m.partitionsTouched("logs-bucket/logs/2026/12/10/13/"), m.partitionsTouched("logs-bucket/logs/"));
        }
        System.out.println("  » Não há pastas: só chaves com barras. O delimitador agrupa e pula cada \"pasta\" de uma vez (24 chaves examinadas para 24 horas).");
        System.out.println("  » Por hash, cada página de LIST junta resultados das 16 partições. Por faixa, um prefixo estreito mora em 1 ou 2.");
    }

    /** Chaves crescentes numa partição por faixa: o último pedaço leva tudo, mesmo dividindo. */
    static void scenario7_hotPrefixes() {
        title("Cenário 7 — Prefixo quente: 100 mil escritas novas com chave crescente (logs da hora atual)");
        System.out.printf("  %-52s %18s %18s%n", "", "maior partição", "partições");
        for (String mode : new String[]{"faixa, chave crescente", "faixa com split automático, chave crescente", "faixa com split automático, prefixo de hash", "hash, chave crescente"}) {
            boolean hashed = mode.startsWith("hash");
            boolean split = mode.contains("split");
            boolean prefix = mode.contains("prefixo de hash");
            List<String> seed = new ArrayList<>();
            for (int i = 0; i < 20_000; i++) seed.add(key(i, prefix));
            TreeMap<String, Integer> parts = new TreeMap<>();                     // limite inferior → id
            String[] b = quantiles(seed, 8);
            parts.put("", 0);
            for (int i = 0; i < b.length; i++) parts.put(b[i], i + 1);
            int nextId = 9;
            Map<Integer, Integer> window = new HashMap<>();
            TreeMap<String, Integer> all = new TreeMap<>();
            for (String k : seed) all.put(k, 0);
            double shareSum = 0;
            int windows = 0;
            for (int i = 20_000; i < 120_000; i++) {
                String k = key(i, prefix);
                all.put(k, 0);
                int pid = hashed ? Math.floorMod(k.hashCode() * 0x9E3779B1, 8) : parts.floorEntry(k).getValue();
                window.merge(pid, 1, Integer::sum);
                if ((i + 1) % 1_000 == 0) {                                          // fim de uma janela de mil escritas
                    int hot = window.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
                    if (i >= 110_000) { shareSum += window.get(hot) / 1_000.0; windows++; }
                    if (split) {                                                     // divide a partição mais quente ao meio
                        String lo = parts.entrySet().stream().filter(e -> e.getValue() == hot).findFirst().get().getKey();
                        String hi = parts.higherKey(lo);
                        List<String> inside = new ArrayList<>((hi == null ? all.tailMap(lo, true) : all.subMap(lo, true, hi, false)).keySet());
                        if (inside.size() > 2) parts.put(inside.get(inside.size() / 2), nextId++);
                    }
                    window.clear();
                }
            }
            double max = shareSum / windows;
            System.out.printf("  %-52s %16.1f%% %18d%n", mode, 100.0 * max, hashed ? 8 : parts.size());
        }
        System.out.println("  maior partição = em cada janela de mil escritas, a fatia que caiu na partição mais carregada (média das 10 últimas janelas; 8 partições = 12,5% no ideal)");
        System.out.println("  » Com chave crescente, toda escrita nova cai no fim da faixa. Dividir a partição quente não adianta: a metade de cima continua recebendo tudo.");
        System.out.println("  » Um prefixo de hash na chave espalha as escritas, ao custo de não poder mais listar por ordem de tempo com um prefixo só.");
    }

    /** Objetos pequenos: metadado e erasure coding custam mais que os dados. */
    static void scenario8_smallObjects() {
        title("Cenário 8 — Objetos pequenos (modelo: 500 B de metadado por objeto ×3, blocos de 4 KB no disco)");
        long total = 40L * 1000 * 1000 * 1000;
        System.out.printf("  %-30s %12s %14s %18s %18s %20s%n", "40 GB de dados em", "objetos", "metadados", "replicação 3×", "RS(10,4) por objeto", "RS(10,4) empacotado");
        for (long objSize : new long[]{4_000L, 400_000L, 40_000_000L}) {
            long n = total / objSize;
            long metaB = n * 500 * 3;
            long repl = n * roundUp(objSize, 4096) * 3;
            long frag = roundUp((objSize + 9) / 10, 4096);
            long ec = n * frag * 14;
            long packed = (long) (total * 1.4);
            System.out.printf("  %-30s %,12d %14s %18s %18s %20s%n", "objetos de " + human(objSize), n, gb(metaB), gb(repl) + " (" + fmt((double) repl / total, 1) + "×)",
                    gb(ec) + " (" + fmt((double) ec / total, 1) + "×)", gb(packed) + " (1,4×)");
        }
        System.out.println("  » Num objeto de 4 KB, o RS(10,4) faz 14 fragmentos de 400 B, cada um ocupando um bloco de 4 KB: 14×, pior que replicar.");
        System.out.println("  » A saída é empacotar objetos pequenos em volumes grandes e aplicar o erasure coding no volume (a ideia do Haystack e do f4, do Facebook).");
    }

    // ---------- helpers ----------

    static List<String> logKeys() {
        List<String> keys = new ArrayList<>();
        for (int d = 1; d <= 10; d++) for (int h = 0; h < 24; h++) for (int s = 1; s <= 20; s++) for (int i = 0; i < 40; i++)
            keys.add(String.format("logs/2026/12/%02d/%02d/srv%02d-%04d.json", d, h, s, i));
        for (int i = 0; i < 8_000; i++) keys.add(String.format("img/%05d.jpg", i));
        return keys;
    }

    static String key(int i, boolean hashPrefix) {
        String k = String.format("logs/2026/12/11/%09d.json", i);
        if (!hashPrefix) return k;
        return String.format("%02x/", Math.floorMod(k.hashCode() * 0x9E3779B1, 256)) + k;
    }

    static String[] quantiles(List<String> keys, int parts) {
        List<String> sorted = new ArrayList<>(keys);
        sorted.sort(null);
        String[] b = new String[parts - 1];
        for (int i = 1; i < parts; i++) b[i - 1] = sorted.get(i * sorted.size() / parts);
        return b;
    }

    static byte[] bytes(int n, long seed) {
        byte[] b = new byte[n];
        new Random(seed).nextBytes(b);
        return b;
    }

    static long roundUp(long v, long block) {
        return (v + block - 1) / block * block;
    }

    static void row(String label, TransferSim.Result r) {
        System.out.printf("    %-46s %8s× %10s× %9.0f s %8.0f s %10.1f%n", label, fmt(r.meanSentRatio(), 2), fmt(r.p99SentRatio(), 2), r.meanSeconds(), r.p99Seconds(), r.meanRequests());
    }

    static String mb(long b) {
        return b >= 10L * MB ? String.format("%.0f MB", b / (double) MB) : b >= MB ? String.format("%.1f MB", b / (double) MB) : String.format("%.0f KB", b / (double) KB);
    }

    static String gb(long b) {
        return String.format("%.1f GB", b / 1e9);
    }

    static String human(long b) {
        return b >= 1_000_000 ? (b / 1_000_000) + " MB" : (b / 1_000) + " KB";
    }

    static String fmt(double v, int d) {
        return String.format("%." + d + "f", v);
    }
}
