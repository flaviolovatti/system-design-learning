package systemdesign.casestudies.adclicks;

/**
 * Um clique num anúncio, como chega ao pipeline.
 *
 * @param id        click_id gerado no navegador/app (chave de deduplicação)
 * @param ad        índice do anúncio (0 = anúncio viral)
 * @param user      usuário que clicou
 * @param ip        IP de origem (para a regra de fraude)
 * @param eventMs   quando o clique aconteceu (tempo do evento)
 * @param arriveMs  quando chegou ao pipeline (tempo de processamento)
 * @param duplicate true se é uma cópia de um clique já enviado (retentativa do cliente ou reentrega)
 * @param bot       true se veio do robô injetado no cenário de fraude
 * @param appV2     true se veio da versão do app afetada pelo bug do cenário lambda × kappa
 */
record Click(long id, int ad, int user, int ip, long eventMs, long arriveMs, boolean duplicate, boolean bot, boolean appV2) {

    long minute() {
        return eventMs / 60_000;
    }

    String adKey() {
        return ad == 0 ? "ad-viral" : "ad-" + ad;
    }
}
