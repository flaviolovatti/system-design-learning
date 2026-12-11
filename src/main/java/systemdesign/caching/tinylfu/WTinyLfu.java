package systemdesign.caching.tinylfu;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * W-TinyLFU (Einziger, Friedman e Manes, 2017), como no Caffeine: uma janela LRU pequena (1%) recebe toda
 * chave nova; quem sai da janela é candidato e disputa com a vítima da região principal (SLRU com
 * probation 20% e protected 80%). Entra quem tem a maior frequência estimada pelo sketch.
 */
final class WTinyLfu implements Policies.Cache {
    private final String name;
    private final int capacity;
    private int windowCap, mainCap, protectedCap;
    private final LinkedHashMap<Long, Boolean> window, probation, prot;
    final FrequencySketch sketch;
    List<String> log;            // se não for null, registra cada decisão de admissão
    long admitted, rejected;

    static WTinyLfu standard(int capacity) {
        return new WTinyLfu("W-TinyLFU", capacity, 0.01, 1.0, true, true);
    }

    /** Janela começa em 1% e um hill climber ajusta o tamanho dela a cada amostra, como no Caffeine. */
    static WTinyLfu adaptive(int capacity) {
        WTinyLfu w = new WTinyLfu("W-TinyLFU adapt.", capacity, 0.01, 1.0, true, true);
        w.adaptive = true;
        w.stepSize = 0.0625 * capacity;
        return w;
    }

    // hill climber: compara o hit rate de cada amostra com o da anterior e anda na direção que melhorou
    private boolean adaptive;
    private long sampleHits, sampleCount;
    private double previousHitRate, stepSize;
    int maxWindow;

    /**
     * @param windowFrac fração da capacidade na janela LRU (0 = TinyLFU puro, sem janela)
     * @param sketchFactor contadores por linha = sketchFactor × capacidade (arredondado a potência de 2)
     */
    WTinyLfu(String name, int capacity, double windowFrac, double sketchFactor, boolean aging, boolean doorkeeper) {
        this(name, capacity, windowFrac, sketchFactor, aging, doorkeeper ? 10 * capacity : 0);
    }

    /** @param doorBits bits do doorkeeper (0 = sem doorkeeper); o padrão é 1 bit por acesso da amostra */
    WTinyLfu(String name, int capacity, double windowFrac, double sketchFactor, boolean aging, int doorBits) {
        this.name = name;
        this.capacity = capacity;
        this.windowCap = windowFrac == 0 ? 0 : Math.max(1, (int) Math.round(capacity * windowFrac));
        this.mainCap = capacity - windowCap;
        this.protectedCap = (int) (mainCap * 0.8);
        this.window = new LinkedHashMap<>(16, 0.75f, true);
        this.probation = new LinkedHashMap<>(16, 0.75f, true);
        this.prot = new LinkedHashMap<>(16, 0.75f, true);
        int w = Math.max(16, (int) (capacity * sketchFactor));
        int sample = 10 * capacity;
        this.sketch = new FrequencySketch(w, aging, sample, doorBits);
    }

    public boolean access(long key) {
        boolean hit = lookup(key);
        if (adaptive) {
            sampleCount++;
            if (hit) sampleHits++;
            if (sampleCount >= 10L * capacity) climb();
        }
        return hit;
    }

    private void climb() {
        double hitRate = (double) sampleHits / sampleCount;
        double delta = hitRate - previousHitRate;
        double amount = delta >= 0 ? stepSize : -stepSize;
        stepSize = Math.abs(delta) >= 0.05 ? 0.0625 * capacity * Math.signum(amount) : 0.98 * amount;
        previousHitRate = hitRate;
        sampleHits = 0;
        sampleCount = 0;
        int target = (int) Math.max(1, Math.min(capacity - 1, Math.round(windowCap + amount)));
        resizeWindow(target);
    }

    /** Muda o tamanho da janela movendo chaves entre a janela e a probation, sem passar pela admissão. */
    void resizeWindow(int target) {
        windowCap = target;
        mainCap = capacity - windowCap;
        protectedCap = (int) (mainCap * 0.8);
        while (window.size() > windowCap) probation.put(removeEldest(window), Boolean.TRUE);
        while (probation.size() + prot.size() > mainCap) {
            window.put(removeEldest(probation.isEmpty() ? prot : probation), Boolean.TRUE);
        }
        while (prot.size() > protectedCap) probation.put(removeEldest(prot), Boolean.TRUE);
        maxWindow = Math.max(maxWindow, windowCap);
    }

    int windowCap() {
        return windowCap;
    }

    private boolean lookup(long key) {
        sketch.increment(key);
        if (window.get(key) != null) return true;
        if (prot.get(key) != null) return true;
        if (probation.remove(key) != null) {            // segundo acerto: sobe para protected
            prot.put(key, Boolean.TRUE);
            if (prot.size() > protectedCap) {
                long demoted = removeEldest(prot);
                probation.put(demoted, Boolean.TRUE);   // rebaixada vai para o topo da probation
            }
            return true;
        }
        long candidate;
        if (windowCap > 0) {
            window.put(key, Boolean.TRUE);
            if (window.size() <= windowCap) return false;
            candidate = removeEldest(window);
        } else {
            candidate = key;
        }
        if (probation.size() + prot.size() < mainCap) {
            probation.put(candidate, Boolean.TRUE);
            return false;
        }
        LinkedHashMap<Long, Boolean> victimSeg = probation.isEmpty() ? prot : probation;
        long victim = victimSeg.keySet().iterator().next();
        int fc = sketch.estimate(candidate), fv = sketch.estimate(victim);
        boolean admit = fc > fv;
        if (admit) {
            victimSeg.remove(victim);
            probation.put(candidate, Boolean.TRUE);
            admitted++;
        } else {
            rejected++;
        }
        if (log != null) {
            log.add(String.format("candidata %s (freq ~%d) × vítima %s (freq ~%d) -> %s",
                    label(candidate), fc, label(victim), fv, admit ? "entra a candidata, sai " + label(victim)
                            : "fica " + label(victim) + ", " + label(candidate) + " descartada"));
        }
        return false;
    }

    static String label(long k) {
        return k >= 0 && k < 26 ? String.valueOf((char) ('A' + k)) : String.valueOf(k);
    }

    private static long removeEldest(LinkedHashMap<Long, Boolean> m) {
        Iterator<Long> it = m.keySet().iterator();
        long k = it.next();
        it.remove();
        return k;
    }

    String contents() {
        return "janela " + keys(window) + "  probation " + keys(probation) + "  protected " + keys(prot);
    }

    private static String keys(LinkedHashMap<Long, Boolean> m) {
        StringBuilder sb = new StringBuilder("[");
        for (long k : m.keySet()) sb.append(sb.length() > 1 ? " " : "").append(label(k));
        return sb.append(']').toString();
    }

    public String name() {
        return name;
    }
}
