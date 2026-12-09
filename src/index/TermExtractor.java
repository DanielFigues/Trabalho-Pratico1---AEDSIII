package index;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Transforma textos em termos para as listas invertidas. O mesmo tratamento é usado
 * ao indexar e ao pesquisar, para que "Counter-Strike", "counter strike" e
 * "COUNTER" encontrem os mesmos jogos.
 *
 * <ul>
 *   <li><b>Nome</b>: minúsculas, sem acentos, separado em palavras em tudo que não é
 *       letra ou número. Palavras muito comuns (stop words como "the", "of", "de") e
 *       palavras de uma letra são descartadas, porque estariam em milhares de jogos e
 *       não ajudam a filtrar. Números são mantidos ("2", "3d"), pois diferenciam
 *       continuações como "Portal 2".</li>
 *   <li><b>Gênero</b>: cada gênero da lista é um termo inteiro ("free to play",
 *       "early access"), só normalizado para minúsculas e sem acentos.</li>
 * </ul>
 */
public final class TermExtractor {

    private static final Set<String> STOP_WORDS = Set.of(
            "the", "of", "and", "a", "an", "in", "on", "to", "for", "with", "at", "by",
            "from", "or", "is", "it", "my", "your", "de", "da", "do", "das", "dos",
            "e", "o", "os", "as", "la", "le", "el", "les", "der", "die", "und");

    private TermExtractor() {}

    public static String normalize(String s) {
        if (s == null) return "";
        String semAcento = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return semAcento.toLowerCase().trim();
    }

    /** Termos (sem repetição) do nome de um jogo ou de uma consulta por nome. */
    public static Set<String> nameTerms(String name) {
        Set<String> terms = new LinkedHashSet<>();
        for (String w : normalize(name).split("[^\\p{L}\\p{N}]+")) {
            boolean numero = !w.isEmpty() && w.chars().allMatch(Character::isDigit);
            if (w.isEmpty() || STOP_WORDS.contains(w) || (w.length() < 2 && !numero)) {
                continue;
            }
            terms.add(w);
        }
        return terms;
    }

    /** Termos (sem repetição) de uma lista de gêneros. */
    public static Set<String> genreTerms(List<String> genres) {
        Set<String> terms = new LinkedHashSet<>();
        if (genres != null) {
            for (String g : genres) {
                String t = normalize(g).replaceAll("\\s+", " ");
                if (!t.isEmpty()) terms.add(t);
            }
        }
        return terms;
    }
}
