package systemdesign.casestudies.llmserving;

/**
 * Custo modelado de um passo da GPU. Tudo aqui é premissa declarada, não medição de hardware real.
 *
 * <ul>
 *   <li>Modelo com 8 bilhões de parâmetros em 16 bits: 16 GB de pesos lidos a cada passo.</li>
 *   <li>Banda de memória da GPU: 2 TB/s (premissa) → 8 ms só para ler os pesos.</li>
 *   <li>Computação efetiva: 300 TFLOP/s (premissa), 2 FLOPs por parâmetro por token → 0,0533 ms por token.</li>
 *   <li>KV por token = 2 (K e V) × 32 camadas × 8 cabeças KV × 128 dimensões × 2 bytes = 128 KiB.</li>
 * </ul>
 *
 * Um passo custa o maior entre o tempo de memória (pesos + KV lido) e o de computação (tokens processados).
 * A atenção quadrática do prefill é ignorada (premissa).
 */
final class Model {

    static final double WEIGHTS_MS = 16e9 / 2e12 * 1000;               // 8 ms
    static final long KV_BYTES_PER_TOKEN = 2L * 32 * 8 * 128 * 2;      // 131.072 B
    static final double KV_MS_PER_TOKEN = KV_BYTES_PER_TOKEN / 2e12 * 1000; // 0,0000655 ms
    static final double FLOP_MS_PER_TOKEN = 2 * 8e9 / 300e12 * 1000;   // 0,0533 ms
    static final double PCIE_BYTES_PER_MS = 25e9 / 1000;               // swap GPU ↔ CPU: 25 GB/s (premissa)
    static final double NET_BYTES_PER_MS = 25e9 / 1000;                // KV entre nós (desagregação): 25 GB/s (premissa)

    private Model() {
    }

    static double memoryMs(long kvTokensRead) {
        return WEIGHTS_MS + kvTokensRead * KV_MS_PER_TOKEN;
    }

    static double computeMs(long tokens) {
        return tokens * FLOP_MS_PER_TOKEN;
    }

    static double stepMs(long computeTokens, long kvTokensRead) {
        return Math.max(memoryMs(kvTokensRead), computeMs(computeTokens));
    }
}
