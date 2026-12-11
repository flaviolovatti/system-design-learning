package systemdesign.observability.logs;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Etapa de processamento: transformar linhas em campos e mascarar dados sensíveis.
 *
 * Texto livre exige um regex que adivinha o formato; ele quebra quando um serviço muda o formato
 * ou quando uma stack trace ocupa várias linhas. Log estruturado (JSON) já chega com os campos.
 */
final class Parsing {

    /** O regex "oficial" do time para o formato de texto: ts [LEVEL] servico trace=... - mensagem. */
    static final Pattern TEXT = Pattern.compile("^(\\d+) \\[(DEBUG|INFO|WARN|ERROR)\\] (\\S+) trace=(\\w+) - (.*)$");
    static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+");

    record Stats(int lines, int parsed, int unparsed, int orphanStackLines) {
    }

    /**
     * Gera as linhas de texto como chegariam ao agente: a partir da metade, o serviço "pagamentos" muda
     * o formato (level=ERROR em vez de [ERROR]) e 30% dos ERROR vêm com uma stack trace de 3 linhas.
     */
    static List<String> textLines(List<LogGen.Event> events, java.util.Random rnd) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < events.size(); i++) {
            LogGen.Event e = events.get(i);
            String line = e.text();
            if (i > events.size() / 2 && e.service().equals("pagamentos"))
                line = e.ts() + " level=" + e.level() + " svc=pagamentos trace=" + e.traceId() + " msg=" + e.msg();
            out.add(line);
            if (e.level() == LogGen.Level.ERROR && rnd.nextInt(10) < 3) {
                out.add("java.net.SocketTimeoutException: Read timed out");
                out.add("\tat com.loja.pagamentos.Cliente.cobrar(Cliente.java:87)");
                out.add("\tat com.loja.checkout.Fluxo.finalizar(Fluxo.java:142)");
            }
        }
        return out;
    }

    static Stats parseText(List<String> lines) {
        int ok = 0, bad = 0, orphan = 0;
        for (String l : lines) {
            if (TEXT.matcher(l).matches()) ok++;
            else { bad++; if (l.startsWith("\tat ") || l.startsWith("java.")) orphan++; }
        }
        return new Stats(lines.size(), ok, bad, orphan);
    }

    /** JSON: a stack trace vai dentro do campo msg (escapada), então é sempre um evento só. */
    static Stats parseJson(List<LogGen.Event> events) {
        int ok = 0;
        for (LogGen.Event e : events) {
            String j = e.json();
            if (j.startsWith("{\"ts\":") && j.contains("\"level\":\"") && j.endsWith("\"}")) ok++;
        }
        return new Stats(events.size(), ok, events.size() - ok, 0);
    }

    /** Conta quantas linhas guardadas ainda têm um e-mail visível. */
    static int leaked(List<String> stored) {
        int n = 0;
        for (String s : stored) if (EMAIL.matcher(s).find()) n++;
        return n;
    }

    static String mask(String s) {
        Matcher m = EMAIL.matcher(s);
        return m.replaceAll("***@***");
    }
}
