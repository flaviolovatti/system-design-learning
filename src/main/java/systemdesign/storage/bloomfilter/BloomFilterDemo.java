package systemdesign.storage.bloomfilter;

import static systemdesign.common.Console.title;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * Demo do Bloom filter em 7 cenários.
 * Acompanhe a saída junto com docs/storage/17-bloom-filter.html.
 */
public class BloomFilterDemo {

    /** Quantas chaves ausentes consultar para medir a taxa de falso positivo. */
    static final int PROBES = 1_000_000;

    public static void main(String[] args) {
        Locale.setDefault(Locale.forLanguageTag("pt-BR"));
        scenario1_bitByBit();
        scenario2_sizing();
        scenario3_numberOfHashes();
        scenario4_overfilling();
        scenario5_savingDiskReads();
        scenario6_removal();
        scenario7_union();
    }

    /** Um filtro minúsculo (32 bits, 3 hashes) para ver cada bit ser ligado e o falso positivo acontecer. */
    static void scenario1_bitByBit() {
        title("Cenário 1 — Bit a bit (m = 32 bits, k = 3 hashes)");
        BloomFilter f = new BloomFilter(32, 3);
        List<String> added = List.of("gato", "cachorro", "peixe", "coelho", "papagaio");
        System.out.println("                      " + ruler(32));
        for (String w : added) {
            f.add(w);
            System.out.printf("  add %-10s %s  %s  bits ligados: %d%n", w, positions(f, w), bits(f), f.bitCount());
        }
        System.out.println();
        System.out.println("  consultas:");
        for (String w : List.of("gato", "peixe", "tartaruga", "hamster")) {
            query(f, w, added);
        }
        System.out.println();
        System.out.println("  quantos animais ausentes até o próximo falso positivo?");
        String[] candidates = {"cavalo", "vaca", "ovelha", "cabra", "galinha", "pato", "ganso", "porco", "burro", "lhama",
                "zebra", "girafa", "leão", "tigre", "urso", "lobo", "raposa", "esquilo", "castor", "lontra", "foca", "baleia",
                "golfinho", "tubarão", "polvo", "lula", "camarão", "caranguejo", "sapo", "cobra", "lagarto", "jacaré"};
        int tested = 0;
        for (String w : candidates) {
            tested++;
            if (f.mightContain(w)) {
                query(f, w, added);
                System.out.printf("  » %d animais testados até achar um. Teoria com 5 elementos: %.1f%% de chance por consulta.%n",
                        tested, 100 * BloomFilter.theoreticalFpp(32, 3, 5));
                break;
            }
        }
        System.out.println("  » \"NÃO\" é sempre certo: um bit 0 prova que a chave nunca passou por ali. \"TALVEZ\" pode ser coincidência.");
    }

    /** Quanto espaço custa cada taxa de falso positivo, e se a medição bate com a fórmula. */
    static void scenario2_sizing() {
        title("Cenário 2 — Dimensionamento: n = 100 mil e-mails, " + fmtInt(PROBES) + " consultas de e-mails ausentes");
        int n = 100_000;
        List<String> keys = emails(n, "cadastrado");
        long rawBytes = keys.stream().mapToLong(k -> k.getBytes(StandardCharsets.UTF_8).length).sum();
        System.out.printf("  %-8s %12s %10s %4s %10s %10s %10s%n", "alvo p", "m (bits)", "bits/elem", "k", "tamanho", "teoria", "medido");
        for (double p : new double[]{0.10, 0.01, 0.001, 0.0001}) {
            BloomFilter f = BloomFilter.forCapacity(n, p);
            keys.forEach(f::add);
            double measured = measureFpp(f, "ausente");
            System.out.printf("  %-8s %12s %10.1f %4d %10s %9.3f%% %9.3f%%%n",
                    pct(p), fmtInt(f.bits()), (double) f.bits() / n, f.hashes(), kb(f.sizeInBytes()),
                    100 * BloomFilter.theoreticalFpp(f.bits(), f.hashes(), n), 100 * measured);
        }
        System.out.printf("  só os bytes dos e-mails (sem a estrutura de um HashSet): %s%n", kb(rawBytes));
        System.out.println("  » Cada 10x a menos de falso positivo custa só +4,8 bits por elemento.");
        System.out.println("  » O tamanho não depende do tamanho da chave: um e-mail ou uma URL de 2 KB custam o mesmo.");
    }

    /** Com m/n fixo (8 bits por elemento), poucos hashes desperdiçam bits e muitos enchem o filtro. */
    static void scenario3_numberOfHashes() {
        title("Cenário 3 — Quantos hashes? (n = 100 mil, m = 800 mil bits: 8 bits por elemento)");
        int n = 100_000, m = 800_000;
        List<String> keys = emails(n, "cadastrado");
        System.out.printf("  %3s %10s %10s %14s%n", "k", "teoria", "medido", "bits ligados");
        for (int k = 1; k <= 12; k++) {
            BloomFilter f = new BloomFilter(m, k);
            keys.forEach(f::add);
            double measured = measureFpp(f, "ausente");
            String mark = k == BloomFilter.optimalHashes(n, m) ? "  ← ótimo: (m/n)·ln 2 = 5,5, arredondado" : "";
            System.out.printf("  %3d %9.2f%% %9.2f%% %13.1f%%%s%n", k, 100 * BloomFilter.theoreticalFpp(m, k, n), 100 * measured,
                    100 * f.fillRatio(), mark);
        }
        System.out.println("  » No ótimo, metade dos bits fica ligada: o filtro carrega o máximo de informação por bit.");
    }

    /** Filtro dimensionado para 10 mil recebendo muito mais: a taxa de falso positivo dispara. */
    static void scenario4_overfilling() {
        title("Cenário 4 — Filtro cheio demais (dimensionado para 10 mil a 1%)");
        BloomFilter f = BloomFilter.forCapacity(10_000, 0.01);
        System.out.printf("  m = %s bits (%s), k = %d%n", fmtInt(f.bits()), kb(f.sizeInBytes()), f.hashes());
        System.out.printf("  %12s %14s %10s %18s%n", "adicionados", "bits ligados", "medido", "estimativa de n");
        int inserted = 0;
        for (int target : new int[]{5_000, 10_000, 20_000, 50_000, 100_000}) {
            while (inserted < target) f.add("item-" + inserted++);
            System.out.printf("  %12s %13.1f%% %9.2f%% %18s%n", fmtInt(target), 100 * f.fillRatio(),
                    100 * measureFpp(f, "ausente"), fmtInt(Math.round(f.estimatedCount())));
        }
        System.out.println("  » O filtro não avisa que lotou: ele só vai respondendo \"talvez\" para tudo.");
        System.out.println("  » Monitore os bits ligados (ou n estimado) e dimensione para o crescimento; ou use um filtro escalável.");
    }

    /** O uso clássico: evitar ir ao disco por chaves que não existem. */
    static void scenario5_savingDiskReads() {
        title("Cenário 5 — Disco poupado: \"este nome de usuário está livre?\"");
        int n = 100_000, lookups = 200_000;
        List<String> users = emails(n, "user");
        Random rnd = new Random(42);
        List<String> workload = new ArrayList<>(lookups);
        for (int i = 0; i < lookups; i++) {
            workload.add(rnd.nextInt(10) == 0 ? users.get(rnd.nextInt(n)) : "novo-nome-" + i);   // 90% ausentes
        }
        System.out.printf("  %s usuários no disco; %s consultas, 90%% de nomes que não existem%n", fmtInt(n), fmtInt(lookups));
        System.out.printf("  %-22s %14s %18s %10s%n", "", "leituras disco", "leituras à toa", "memória");
        for (boolean useFilter : new boolean[]{false, true}) {
            BloomFilter filter = BloomFilter.forCapacity(n, 0.01);
            GuardedStore store = new GuardedStore(filter, useFilter);
            users.forEach(u -> store.put(u, "perfil de " + u));
            workload.forEach(store::get);
            System.out.printf("  %-22s %14s %18s %10s%n", useFilter ? "com Bloom filter (1%)" : "sem filtro",
                    fmtInt(store.diskReads()), fmtInt(store.wastedReads()), useFilter ? kb(filter.sizeInBytes()) : "—");
        }
        System.out.println("  » Os nomes que existem continuam indo ao disco (o filtro não guarda o valor, só a presença).");
        System.out.println("  » Das ~180 mil leituras à toa, sobram ~1.800: o 1% de falso positivo de 180 mil ausentes.");
    }

    /** Por que não dá para remover de um Bloom filter comum, e o que o counting filter muda. */
    static void scenario6_removal() {
        title("Cenário 6 — Remoção: Bloom filter comum × counting Bloom filter");
        int n = 10_000;
        List<String> keys = emails(n, "sessao");
        List<String> toRemove = keys.subList(0, 1_000);
        List<String> kept = keys.subList(1_000, n);

        BloomFilter plain = BloomFilter.forCapacity(n, 0.01);
        keys.forEach(plain::add);
        toRemove.forEach(plain::unsafeRemove);
        long falseNegatives = kept.stream().filter(k -> !plain.mightContain(k)).count();
        System.out.printf("  comum: removi 1.000 desligando os bits deles → %s dos %s que FICARAM agora dão \"não está\" (falso negativo)%n",
                fmtInt(falseNegatives), fmtInt(kept.size()));

        CountingBloomFilter counting = CountingBloomFilter.forCapacity(n, 0.01);
        keys.forEach(counting::add);
        toRemove.forEach(counting::remove);
        long cfn = kept.stream().filter(k -> !counting.mightContain(k)).count();
        long stillThere = toRemove.stream().filter(counting::mightContain).count();
        System.out.printf("  counting: removi os mesmos 1.000 → %d falsos negativos; %d dos removidos ainda dão \"talvez\" (falso positivo comum)%n",
                cfn, stillThere);
        System.out.printf("  memória: comum %s, counting %s (contadores de 4 bits); maior contador usado: %d de %d%n",
                kb(plain.sizeInBytes()), kb(counting.packedSizeInBytes()), counting.maxCounter(), CountingBloomFilter.MAX);

        String ghost = null;
        for (int i = 0; ghost == null; i++) {
            if (counting.mightContain("nunca-adicionado-" + i)) ghost = "nunca-adicionado-" + i;
        }
        counting.remove(ghost);
        long afterGhost = kept.stream().filter(k -> !counting.mightContain(k)).count();
        System.out.printf("  removi \"%s\", que NUNCA foi adicionado (mas dava falso positivo) → %d falsos negativos%n", ghost, afterGhost);
        System.out.println("  » Remover só é seguro para o que você tem certeza de que adicionou.");
    }

    /** OR de dois filtros = filtro da união. Útil para juntar filtros vindos de máquinas diferentes. */
    static void scenario7_union() {
        title("Cenário 7 — União: dois crawlers, um filtro de \"URLs já visitadas\"");
        int each = 50_000;
        BloomFilter a = BloomFilter.forCapacity(2 * each, 0.01);
        BloomFilter b = BloomFilter.forCapacity(2 * each, 0.01);
        List<String> urlsA = urls(each, "a"), urlsB = urls(each, "b");
        urlsA.forEach(a::add);
        urlsB.forEach(b::add);
        BloomFilter merged = a.union(b);

        BloomFilter direct = BloomFilter.forCapacity(2 * each, 0.01);
        urlsA.forEach(direct::add);
        urlsB.forEach(direct::add);

        boolean allFound = urlsA.stream().allMatch(merged::mightContain) && urlsB.stream().allMatch(merged::mightContain);
        boolean identical = true;
        for (int i = 0; i < merged.bits(); i++) {
            if (merged.bit(i) != direct.bit(i)) { identical = false; break; }
        }
        System.out.printf("  crawler A: %s URLs · crawler B: %s URLs · cada filtro %s%n", fmtInt(each), fmtInt(each), kb(a.sizeInBytes()));
        System.out.printf("  A OR B encontra todas as %s URLs: %s%n", fmtInt(2 * each), allFound ? "sim" : "NÃO");
        System.out.printf("  A OR B é bit a bit igual a um filtro que recebeu as duas listas: %s%n", identical ? "sim" : "NÃO");
        System.out.printf("  falso positivo da união: %.2f%%%n", 100 * measureFpp(merged, "nova-url"));
        System.out.println("  » Mandar 117 KB pela rede é bem mais barato que mandar 50 mil URLs. Exige o mesmo m, k e hash nos dois.");
    }

    // ---------- helpers ----------

    static double measureFpp(BloomFilter f, String prefix) {
        int fp = 0;
        for (int i = 0; i < PROBES; i++) {
            if (f.mightContain(prefix + "-" + i + "@nao-existe.com")) fp++;
        }
        return (double) fp / PROBES;
    }

    static void query(BloomFilter f, String w, List<String> added) {
        int[] pos = f.positionsOf(w);
        String detail = Arrays.stream(pos).mapToObj(p -> p + (f.bit(p) ? "=1" : "=0")).collect(Collectors.joining(" "));
        boolean maybe = f.mightContain(w);
        String verdict = !maybe ? "NÃO está (certeza)" : added.contains(w) ? "TALVEZ → está mesmo" : "TALVEZ → FALSO POSITIVO";
        System.out.printf("    %-10s bits %-18s → %s%n", w, detail, verdict);
        if (maybe && !added.contains(w)) {
            for (int p : pos) {
                List<String> owners = added.stream().filter(a -> Arrays.stream(f.positionsOf(a)).anyMatch(q -> q == p)).toList();
                System.out.printf("      bit %2d foi ligado por %s%n", p, String.join(", ", owners));
            }
        }
    }

    static String bits(BloomFilter f) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < f.bits(); i++) sb.append(f.bit(i) ? '1' : '·');
        return sb.toString();
    }

    static String ruler(int m) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < m; i++) sb.append(i % 10 == 0 ? (char) ('0' + i / 10) : ' ');
        return sb.toString();
    }

    static String positions(BloomFilter f, String w) {
        return Arrays.stream(f.positionsOf(w)).mapToObj(p -> String.format("%2d", p)).collect(Collectors.joining(",", "[", "]"));
    }

    static List<String> emails(int n, String prefix) {
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(prefix + "." + i + "@exemplo.com.br");
        return out;
    }

    static List<String> urls(int n, String host) {
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add("https://site-" + host + ".com/pagina/" + i);
        return out;
    }

    static String pct(double p) {
        return (p * 100 >= 1 ? String.format("%.0f", p * 100) : String.format("%s", p * 100).replace('.', ',')) + "%";
    }

    static String kb(long bytes) {
        return bytes >= 1024 * 1024 ? String.format("%.1f MB", bytes / 1048576.0) : String.format("%.1f KB", bytes / 1024.0);
    }

    static String fmtInt(long v) {
        return String.format("%,d", v);
    }
}
