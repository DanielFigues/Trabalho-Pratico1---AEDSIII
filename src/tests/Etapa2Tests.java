package tests;

import index.BPlusTree;
import index.ExtensibleHash;
import index.IndexedGameRepository;
import index.IndexedGameRepository.IndexType;
import index.InvertedList;
import index.TermExtractor;
import model.Game;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;

/**
 * Testes automáticos da Etapa 2 (sem biblioteca externa, rodam com "java").
 *
 * Como executar (a partir da pasta raiz do projeto):
 *   javac -d out $(find src -name "*.java")
 *   java -cp out tests.Etapa2Tests [caminho/do/arquivo.bin]
 *
 * Cada estrutura é comparada com um "oráculo" em memória (TreeMap, HashMap, ...)
 * depois de milhares de operações aleatórias, e as regras de cada estrutura são
 * conferidas no meio do caminho. Por último, o CRUD indexado roda sobre uma CÓPIA
 * do arquivo de dados real (o original não é alterado) e os quatro índices são
 * comparados com o arquivo de dados.
 */
public class Etapa2Tests {

    private static int checks = 0;
    private static int failures = 0;
    private static Path tmp;

    public static void main(String[] args) throws IOException {
        tmp = Files.createTempDirectory("etapa2tests");
        try {
            testBPlusTree();
            testExtensibleHash();
            testInvertedList();
            testRepository(args.length > 0 ? args[0] : "data/steam.bin");
        } finally {
            deleteTree(tmp.toFile());
        }
        System.out.println();
        System.out.println(checks + " verificações, " + failures + " falha(s).");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(boolean ok, String description) {
        checks++;
        if (!ok) {
            failures++;
            if (failures <= 20) System.out.println("  FALHOU: " + description);
        }
    }

    private static String tmpFile(String name) {
        return tmp.resolve(name).toString();
    }

    // ---------------------------------------------------------------
    // Árvore B+
    // ---------------------------------------------------------------

    private static void testBPlusTree() throws IOException {
        System.out.println("== Árvore B+ (comparada com TreeMap) ==");
        Random rnd = new Random(1);
        for (int order : new int[]{3, 4, 5, 8, 64}) {
            int antes = failures;
            BPlusTree t = BPlusTree.create(tmpFile("b" + order + ".db"), order);
            TreeMap<Integer, Long> oraculo = new TreeMap<>();
            for (int op = 0; op < 20000; op++) {
                int k = rnd.nextInt(4000);
                int tipo = rnd.nextInt(10);
                if (tipo < 5) {
                    boolean ok = t.insert(k, op);
                    check(ok == !oraculo.containsKey(k), "insert " + k + " ordem " + order);
                    if (ok) oraculo.put(k, (long) op);
                } else if (tipo < 8) {
                    check(t.delete(k) == (oraculo.remove(k) != null), "delete " + k + " ordem " + order);
                } else if (tipo < 9) {
                    check(t.search(k) == oraculo.getOrDefault(k, -1L), "search " + k + " ordem " + order);
                } else {
                    boolean ok = t.updateValue(k, -7);
                    check(ok == oraculo.containsKey(k), "update " + k);
                    if (ok) oraculo.put(k, -7L);
                }
                if (op % 1000 == 0) {
                    String e = t.checkInvariants();
                    check(e == null, "regras da árvore (ordem " + order + "): " + e);
                }
            }
            List<long[]> faixa = t.range(500, 1500, Integer.MAX_VALUE);
            List<Integer> esperado = new ArrayList<>(oraculo.subMap(500, true, 1500, true).keySet());
            check(faixa.size() == esperado.size(), "busca por intervalo (ordem " + order + ")");
            for (int i = 0; i < Math.min(faixa.size(), esperado.size()); i++) {
                check(faixa.get(i)[0] == esperado.get(i), "ordem do intervalo");
            }
            t.close();
            t = BPlusTree.open(tmpFile("b" + order + ".db"));
            check(t.getOrder() == order && t.size() == oraculo.size(), "reabrir mantém ordem e tamanho");
            for (Map.Entry<Integer, Long> e : oraculo.entrySet()) {
                check(t.search(e.getKey()) == e.getValue(), "busca após reabrir");
            }
            int[] st = t.stats();
            for (int k : new ArrayList<>(oraculo.keySet())) {
                check(t.delete(k), "remoção total");
            }
            check(t.checkInvariants() == null && t.size() == 0, "árvore vazia após remover tudo");
            t.close();
            System.out.printf("  ordem %2d: ok=%s (%d chaves, altura %d, depois esvaziada)%n", order,
                    failures == antes, st[3], st[0]);
        }
    }

    // ---------------------------------------------------------------
    // Hashing Estendido
    // ---------------------------------------------------------------

    private static void testExtensibleHash() throws IOException {
        System.out.println("== Hashing Estendido (comparado com HashMap) ==");
        Random rnd = new Random(2);
        for (int cap : new int[]{1, 3, 50, 542}) {
            int antes = failures;
            String d = tmpFile("hd" + cap + ".db"), c = tmpFile("hc" + cap + ".db");
            ExtensibleHash h = ExtensibleHash.create(d, c, cap);
            Map<Integer, Long> oraculo = new HashMap<>();
            int faixa = cap == 1 ? 3000 : 1_000_000;
            for (int op = 0; op < 20000; op++) {
                int k = rnd.nextInt(faixa);
                int tipo = rnd.nextInt(10);
                if (tipo < 5) {
                    boolean ok = h.insert(k, op);
                    check(ok == !oraculo.containsKey(k), "insert hash");
                    if (ok) oraculo.put(k, (long) op);
                    check(h.hash(k) == Math.floorMod(k, 1 << h.getGlobalDepth()), "h(k) = k mod 2^p");
                } else if (tipo < 7) {
                    check(h.delete(k) == (oraculo.remove(k) != null), "delete hash");
                } else if (tipo < 9) {
                    check(h.search(k) == oraculo.getOrDefault(k, -1L), "search hash");
                } else {
                    boolean ok = h.updateValue(k, -3);
                    check(ok == oraculo.containsKey(k), "update hash");
                    if (ok) oraculo.put(k, -3L);
                }
                if (op % 2000 == 0) {
                    String e = h.checkInvariants();
                    check(e == null, "regras do hash: " + e);
                }
            }
            h.close();
            h = ExtensibleHash.open(d, c);
            for (Map.Entry<Integer, Long> e : oraculo.entrySet()) {
                check(h.search(e.getKey()) == e.getValue(), "busca após reabrir");
            }
            int[] st = h.stats();
            check(st[3] == oraculo.size() && st[4] <= cap, "contagem de pares e capacidade");
            h.close();
            System.out.printf("  cesto de %3d: ok=%s (p = %d, %d cestos)%n", cap, failures == antes, st[0], st[2]);
        }
    }

    // ---------------------------------------------------------------
    // Lista invertida
    // ---------------------------------------------------------------

    private static void testInvertedList() throws IOException {
        System.out.println("== Lista invertida (comparada com Map<termo, conjunto de ids>) ==");
        int antes = failures;
        Random rnd = new Random(3);
        String[] termos = {"action", "indie", "rpg", "war", "portal", "2", "zombie", "space", "racing", "puzzle"};
        Map<String, List<Integer>> inicial = new HashMap<>();
        Map<String, Set<Integer>> oraculo = new HashMap<>();
        for (int id = 1; id <= 300; id++) {
            String t = termos[rnd.nextInt(termos.length)];
            inicial.computeIfAbsent(t, k -> new ArrayList<>()).add(id);
            oraculo.computeIfAbsent(t, k -> new HashSet<>()).add(id);
        }
        String path = tmpFile("lista.db");
        InvertedList lista = InvertedList.build(path, 4, inicial);
        for (int op = 0; op < 5000; op++) {
            String t = rnd.nextInt(5) == 0 ? "novo" + rnd.nextInt(20) : termos[rnd.nextInt(termos.length)];
            int id = rnd.nextInt(600) + 1;
            Set<Integer> s = oraculo.computeIfAbsent(t, k -> new HashSet<>());
            if (rnd.nextBoolean()) {
                if (!s.contains(id)) {
                    lista.add(t, id);
                    s.add(id);
                }
            } else {
                check(lista.remove(t, id) == s.remove(id), "remove " + t + "/" + id);
            }
        }
        lista.close();
        lista = InvertedList.open(path);
        for (Map.Entry<String, Set<Integer>> e : oraculo.entrySet()) {
            List<Integer> ids = lista.get(e.getKey());
            check(ids.size() == e.getValue().size() && new HashSet<>(ids).equals(e.getValue()),
                    "lista do termo " + e.getKey());
            check(lista.count(e.getKey()) == e.getValue().size(), "contador do termo " + e.getKey());
        }
        lista.close();

        check(TermExtractor.nameTerms("Counter-Strike: Global Offensive").equals(
                new java.util.LinkedHashSet<>(List.of("counter", "strike", "global", "offensive"))), "termos do nome");
        check(TermExtractor.nameTerms("The Witcher 3").equals(
                new java.util.LinkedHashSet<>(List.of("witcher", "3"))), "stop words e números");
        check(TermExtractor.nameTerms("Pokémon").contains("pokemon"), "acentos removidos");
        check(TermExtractor.genreTerms(List.of("Free to Play", "Action")).contains("free to play"), "gênero inteiro");
        System.out.println("  ok=" + (failures == antes));
    }

    // ---------------------------------------------------------------
    // CRUD indexado sobre uma cópia da base real
    // ---------------------------------------------------------------

    private static void testRepository(String realFile) throws IOException {
        System.out.println("== CRUD com índices sobre uma cópia de " + realFile + " ==");
        File real = new File(realFile);
        if (!real.isFile()) {
            System.out.println("  (arquivo não encontrado, teste pulado)");
            return;
        }
        int antes = failures;
        Path dados = tmp.resolve("steam.bin");
        Files.copy(real.toPath(), dados, StandardCopyOption.REPLACE_EXISTING);
        String idx = tmp.resolve("indices").toString();
        PrintStream mudo = new PrintStream(OutputStream.nullOutputStream());

        IndexedGameRepository repo = IndexedGameRepository.open(dados.toString(), idx, mudo);
        check(repo.checkConsistency().isEmpty(), "índices coerentes logo após a construção");

        // Oráculo: id -> registro (toString), lido do arquivo de dados.
        Map<Integer, String> oraculo = new HashMap<>();
        Map<Integer, Game> jogos = new HashMap<>();
        repo.data().forEachValidWithAddress((addr, g) -> {
            oraculo.put(g.getId(), g.toString());
            jogos.put(g.getId(), g);
        });
        List<Integer> ids = new ArrayList<>(oraculo.keySet());
        System.out.println("  base com " + ids.size() + " registros válidos");

        Random rnd = new Random(4);
        IndexType[] vias = {IndexType.BPLUS, IndexType.HASH};
        String[] generos = {"Action", "Indie", "Strategy", "RPG", "Puzzle"};
        for (int op = 0; op < 3000; op++) {
            IndexType via = vias[rnd.nextInt(2)];
            int tipo = rnd.nextInt(4);
            if (tipo == 0) { // create
                boolean novoId = rnd.nextBoolean();
                int id = novoId ? 5_000_000 + rnd.nextInt(1_000_000) : ids.get(rnd.nextInt(ids.size()));
                Game g = new Game(id, "Teste " + rnd.nextInt(100) + " war", "Dev", LocalDate.of(2020, 1, 1),
                        new ArrayList<>(List.of(generos[rnd.nextInt(generos.length)])), 1.5f, 1, 2);
                int r = repo.create(g, via);
                check((r > 0) == !oraculo.containsKey(id), "create " + id);
                if (r > 0) {
                    oraculo.put(id, g.toString());
                    jogos.put(id, g);
                    ids.add(id);
                }
            } else if (tipo == 1) { // read
                int id = rnd.nextBoolean() ? ids.get(rnd.nextInt(ids.size())) : rnd.nextInt(2_000_000);
                Game g = repo.read(id, via);
                check(g == null ? !oraculo.containsKey(id) : g.toString().equals(oraculo.get(id)), "read " + id);
            } else if (tipo == 2) { // update (às vezes muda o tamanho, às vezes não)
                int id = ids.get(rnd.nextInt(ids.size()));
                Game atual = jogos.get(id);
                if (atual == null) continue;
                Game novo = new Game(id, rnd.nextBoolean() ? atual.getName() : atual.getName() + " Remastered",
                        atual.getDeveloper(), atual.getReleaseDate(),
                        new ArrayList<>(List.of(generos[rnd.nextInt(generos.length)])),
                        rnd.nextFloat() * 50, atual.getPositiveRatings(), atual.getNegativeRatings());
                check(repo.update(novo, via), "update " + id);
                oraculo.put(id, novo.toString());
                jogos.put(id, novo);
            } else { // delete
                int id = ids.get(rnd.nextInt(ids.size()));
                boolean existia = oraculo.containsKey(id);
                check(repo.delete(id, via) == existia, "delete " + id);
                oraculo.remove(id);
                jogos.remove(id);
            }
            if (op % 1000 == 999) {
                List<String> p = repo.checkConsistency();
                check(p.isEmpty(), "coerência após " + (op + 1) + " operações: " + p);
            }
        }

        // Pesquisa nas listas invertidas = filtro direto sobre o oráculo.
        String[][] consultas = {{"war", ""}, {"", "Strategy"}, {"war", "Strategy"}, {"teste war", "Puzzle"},
                {"portal", ""}, {"counter strike", "Action"}, {"", "Indie;RPG"}};
        for (String[] q : consultas) {
            List<Integer> r = repo.searchInverted(q[0], q[1]);
            Set<String> nt = TermExtractor.nameTerms(q[0]);
            Set<String> gt = TermExtractor.genreTerms(q[1].isEmpty() ? List.of() : List.of(q[1].split(";")));
            Set<Integer> esperado = new HashSet<>();
            for (Game g : jogos.values()) {
                if (TermExtractor.nameTerms(g.getName()).containsAll(nt)
                        && TermExtractor.genreTerms(g.getGenres()).containsAll(gt)) {
                    esperado.add(g.getId());
                }
            }
            check(new HashSet<>(r).equals(esperado), "pesquisa nome='" + q[0] + "' gênero='" + q[1] + "'");
        }

        // Fecha, reabre (sem reconstruir) e confere de novo.
        repo.close();
        repo = IndexedGameRepository.open(dados.toString(), idx, mudo);
        check(repo.checkConsistency().isEmpty(), "índices coerentes após fechar e reabrir");
        for (int i = 0; i < 300; i++) {
            int id = ids.get(rnd.nextInt(ids.size()));
            Game g = repo.read(id, IndexType.HASH);
            check(g == null ? !oraculo.containsKey(id) : g.toString().equals(oraculo.get(id)), "read após reabrir");
        }

        // Desempenho: os mesmos ids lidos pela varredura sequencial, pela B+ e pelo hash.
        int n = 2000, nSeq = 20;
        int[] amostra = new int[n];
        List<Integer> vivos = new ArrayList<>(oraculo.keySet());
        for (int i = 0; i < n; i++) amostra[i] = vivos.get(rnd.nextInt(vivos.size()));
        for (int id : amostra) { repo.read(id, IndexType.BPLUS); repo.read(id, IndexType.HASH); } // aquecimento
        long t0 = System.nanoTime();
        for (int i = 0; i < nSeq; i++) repo.data().read(amostra[i]);
        double seq = (System.nanoTime() - t0) / 1e6 / nSeq;
        t0 = System.nanoTime();
        for (int id : amostra) repo.read(id, IndexType.BPLUS);
        double arv = (System.nanoTime() - t0) / 1e6 / n;
        t0 = System.nanoTime();
        for (int id : amostra) repo.read(id, IndexType.HASH);
        double has = (System.nanoTime() - t0) / 1e6 / n;
        System.out.println("  Tempo médio de uma leitura por id:");
        System.out.printf("    varredura sequencial (TP1): %9.4f ms%n", seq);
        System.out.printf("    Árvore B+                 : %9.4f ms%n", arv);
        System.out.printf("    Hashing Estendido         : %9.4f ms%n", has);
        repo.close();
        System.out.println("  ok=" + (failures == antes));
    }

    private static void deleteTree(File f) {
        File[] filhos = f.listFiles();
        if (filhos != null) for (File c : filhos) deleteTree(c);
        f.delete();
    }
}
