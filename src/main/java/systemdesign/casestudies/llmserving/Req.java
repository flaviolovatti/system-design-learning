package systemdesign.casestudies.llmserving;

/** Uma requisição de geração: prompt, quantos tokens vai gerar e o estado dentro do servidor. */
final class Req {

    final int id;
    final double arrival;
    final int prompt;
    final int out;
    final long[] keys;       // hash encadeado de cada bloco cheio do prompt (para o prefix cache)
    final boolean longPrompt;
    final int conv;          // conversa (−1 se avulsa), usada no roteamento por afinidade

    double ready;            // quando fica disponível para o servidor (chegada ou fim da transferência de KV)
    int target;              // tokens a preencher no prefill (prompt, ou prompt + gerados após preempção)
    int prefilled;
    int ctx;                 // tokens com KV guardado
    int generated;
    int shared;              // blocos do prefix cache em uso
    int priv;                // blocos próprios
    int cachedTokens;        // tokens do prompt reaproveitados do cache na primeira admissão
    boolean admittedOnce;
    double firstTok = -1;
    double lastTok;
    double done = -1;
    int preemptions;

    Req(int id, double arrival, int prompt, int out, long[] keys, boolean longPrompt, int conv) {
        this.id = id;
        this.arrival = arrival;
        this.ready = arrival;
        this.prompt = prompt;
        this.out = out;
        this.keys = keys;
        this.longPrompt = longPrompt;
        this.conv = conv;
        this.target = prompt;
    }

    boolean decoding() {
        return prefilled >= target;
    }

    double ttft() {
        return firstTok - arrival;
    }
}
