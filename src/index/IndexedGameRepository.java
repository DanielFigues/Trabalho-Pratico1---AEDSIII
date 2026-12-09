package index;

import file.GameFile;
import model.Game;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * CRUD com apoio dos índices (Etapa 2).
 *
 * Junta o arquivo de dados ({@link GameFile}) e os quatro índices:
 * <ol>
 *   <li>Árvore B+ (id → endereço) — {@code arvoreBMais.db}</li>
 *   <li>Hashing Estendido (id → endereço) — {@code hashDiretorio.db} e {@code hashCestos.db}</li>
 *   <li>Lista invertida dos termos do nome (termo → ids) — {@code listaInvertidaNome.db}</li>
 *   <li>Lista invertida dos gêneros (gênero → ids) — {@code listaInvertidaGenero.db}</li>
 * </ol>
 *
 * Toda operação que altera o arquivo de dados passa por esta classe, que altera
 * também <b>todos</b> os índices, para que eles fiquem sempre coerentes com os dados.
 * Cada operação recebe qual índice deve ser usado para LOCALIZAR o registro
 * ({@link IndexType}); a mudança em si é refletida em todos.
 *
 * Coerência entre execuções: ao fechar, é gravado {@code indices.meta} com o tamanho
 * e o CRC32 do arquivo de dados. Ao abrir, se o arquivo de dados não bater com o
 * meta (foi alterado fora do programa, o programa foi fechado no meio de uma operação,
 * ou algum índice sumiu), os índices são reconstruídos a partir dos dados.
 */
public class IndexedGameRepository implements AutoCloseable {

    /** Ordem padrão da árvore B+ (máximo de filhos por nó). */
    public static final int DEFAULT_ORDER = 64;
    /** Capacidade do cesto do hash = 2% do tamanho inicial da base. */
    public static final double BUCKET_PERCENT = 2.0;
    /** Ids por bloco nas listas invertidas (nomes: muitos termos raros; gêneros: poucos termos enormes). */
    public static final int NAME_BLOCK_CAPACITY = 8;
    public static final int GENRE_BLOCK_CAPACITY = 128;

    private static final int META_VERSION = 2;

    /** Índice usado para localizar o registro em uma operação. */
    public enum IndexType {
        BPLUS("Árvore B+"), HASH("Hashing Estendido"), INVERTED("Lista invertida");

        public final String label;

        IndexType(String label) { this.label = label; }
    }

    /** Resultado da construção dos índices. */
    public record RebuildReport(int records, int duplicatesRemoved, int order, int bucketCapacity,
                                int initialBase, long millis) {}

    private final String dataPath;
    private final File dir;
    private GameFile data;
    private BPlusTree tree;
    private ExtensibleHash hash;
    private InvertedList byName;
    private InvertedList byGenre;

    private int order;
    private int bucketCapacity;
    private int initialBase;

    /** Linhas descrevendo o que a última operação fez em cada estrutura (mostradas no menu). */
    private final List<String> trace = new ArrayList<>();

    private IndexedGameRepository(String dataPath, String indexDir) {
        this.dataPath = dataPath;
        this.dir = new File(indexDir);
    }

    // ---------------------------------------------------------------
    // Abertura, fechamento e reconstrução
    // ---------------------------------------------------------------

    /** Abre dados e índices; reconstrói os índices se eles não estiverem coerentes com os dados. */
    public static IndexedGameRepository open(String dataPath, String indexDir, PrintStream log) throws IOException {
        return open(dataPath, indexDir, log, false);
    }

    /**
     * @param newBase true quando a base acabou de ser (re)criada: os índices são reconstruídos
     *                e a capacidade do cesto é recalculada como 2% do novo tamanho da base.
     */
    public static IndexedGameRepository open(String dataPath, String indexDir, PrintStream log, boolean newBase)
            throws IOException {
        IndexedGameRepository r = new IndexedGameRepository(dataPath, indexDir);
        r.dir.mkdirs();
        r.data = new GameFile(dataPath);
        int[] meta = r.readMeta();
        String motivo = null;
        if (newBase) {
            motivo = "base de dados recriada";
        } else if (meta == null) {
            motivo = "índices ainda não existem";
        } else if (!r.allFilesExist()) {
            motivo = "algum arquivo de índice está faltando";
        } else if (meta[0] != 1) {
            motivo = "o programa não foi fechado corretamente (opção 0)";
        }
        if (meta != null) {
            r.order = meta[1];
            r.bucketCapacity = meta[2];
            r.initialBase = meta[3];
        }
        if (motivo == null && !r.metaMatchesData()) {
            motivo = "o arquivo de dados mudou desde a última execução";
        }
        if (motivo == null) {
            r.tree = BPlusTree.open(r.path("arvoreBMais.db"));
            r.hash = ExtensibleHash.open(r.path("hashDiretorio.db"), r.path("hashCestos.db"));
            r.byName = InvertedList.open(r.path("listaInvertidaNome.db"));
            r.byGenre = InvertedList.open(r.path("listaInvertidaGenero.db"));
        } else {
            log.println("Construindo os índices (" + motivo + ")...");
            RebuildReport rep = r.rebuild(meta == null ? DEFAULT_ORDER : r.order, newBase || meta == null);
            printRebuild(rep, log);
        }
        r.writeMeta(false); // em uso: se o programa cair, a próxima execução reconstrói
        return r;
    }

    public static void printRebuild(RebuildReport rep, PrintStream log) {
        if (rep.duplicatesRemoved() > 0) {
            log.println("  " + rep.duplicatesRemoved() + " registro(s) com id repetido foram removidos (lápide):"
                    + " o id é chave primária e só a 1ª ocorrência foi mantida.");
        }
        log.printf("  Índices prontos em %d ms: %d registros | Árvore B+ de ordem %d | "
                        + "cesto do hash com até %d pares (2%% de %d registros da base inicial)%n",
                rep.millis(), rep.records(), rep.order(), rep.bucketCapacity(), rep.initialBase());
    }

    /**
     * Apaga e recria os quatro índices lendo o arquivo de dados do início ao fim.
     * Registros válidos com id repetido (a base do TP1 tinha cada jogo 3 vezes) recebem
     * lápide, porque o id é chave primária.
     *
     * @param order   ordem da árvore B+
     * @param newBase se true, a base atual passa a ser a "base inicial" e a capacidade do
     *                cesto é recalculada (2% dela); se false, mantém a capacidade anterior
     */
    public RebuildReport rebuild(int order, boolean newBase) throws IOException {
        long inicio = System.currentTimeMillis();
        closeIndexes();

        List<long[]> pares = new ArrayList<>();          // {id, endereço}
        List<Long> duplicados = new ArrayList<>();
        Map<String, List<Integer>> nomes = new HashMap<>();
        Map<String, List<Integer>> generos = new HashMap<>();
        Set<Integer> vistos = new HashSet<>();
        data.forEachValidWithAddress((addr, g) -> {
            if (!vistos.add(g.getId())) {
                duplicados.add(addr);
                return;
            }
            pares.add(new long[]{g.getId(), addr});
            for (String t : TermExtractor.nameTerms(g.getName())) {
                nomes.computeIfAbsent(t, k -> new ArrayList<>()).add(g.getId());
            }
            for (String t : TermExtractor.genreTerms(g.getGenres())) {
                generos.computeIfAbsent(t, k -> new ArrayList<>()).add(g.getId());
            }
        });
        for (long addr : duplicados) {
            data.deleteAt(addr);
        }

        this.order = order;
        if (newBase || bucketCapacity < 1) {
            initialBase = pares.size();
            bucketCapacity = Math.max(1, (int) Math.ceil(initialBase * BUCKET_PERCENT / 100.0));
        }

        tree = BPlusTree.create(path("arvoreBMais.db"), order);
        hash = ExtensibleHash.create(path("hashDiretorio.db"), path("hashCestos.db"), bucketCapacity);
        for (long[] p : pares) {
            tree.insert((int) p[0], p[1]);
            hash.insert((int) p[0], p[1]);
        }
        byName = InvertedList.build(path("listaInvertidaNome.db"), NAME_BLOCK_CAPACITY, nomes);
        byGenre = InvertedList.build(path("listaInvertidaGenero.db"), GENRE_BLOCK_CAPACITY, generos);
        writeMeta(false);
        return new RebuildReport(pares.size(), duplicados.size(), order, bucketCapacity, initialBase,
                System.currentTimeMillis() - inicio);
    }

    /** Fecha dados e índices e grava o meta como "fechado corretamente". */
    @Override
    public void close() throws IOException {
        if (data == null) return;
        closeIndexes();
        data.close();
        data = null;
        writeMeta(true);
    }

    private void closeIndexes() throws IOException {
        if (tree != null) tree.close();
        if (hash != null) hash.close();
        if (byName != null) byName.close();
        if (byGenre != null) byGenre.close();
        tree = null;
        hash = null;
        byName = null;
        byGenre = null;
    }

    // ---------------------------------------------------------------
    // CRUD com índices
    // ---------------------------------------------------------------

    /**
     * CREATE. O índice escolhido ({@code via}, B+ ou hash) é usado para conferir se o id
     * já existe. Depois o registro vai para o fim do arquivo de dados e o par
     * (id, endereço) entra na árvore B+ e no hash, e o id entra nas duas listas invertidas.
     *
     * @return o id gravado, ou -1 se o id já existia
     */
    public int create(Game g, IndexType via) throws IOException {
        trace.clear();
        if (g.getId() <= 0) {
            g.setId(data.getLastId() + 1);
            trace.add("Id gerado a partir do cabeçalho do arquivo de dados: " + g.getId());
        }
        if (locate(g.getId(), via) >= 0) {
            trace.add("Id " + g.getId() + " já existe: nada foi gravado.");
            return -1;
        }
        long addr = data.append(g);
        trace.add("Arquivo de dados: registro gravado no fim, endereço " + addr + ".");
        tree.insert(g.getId(), addr);
        trace.add("Árvore B+: par (" + g.getId() + ", " + addr + ") inserido (" + tree.getPagesRead()
                + " páginas lidas).");
        hash.insert(g.getId(), addr);
        trace.add(String.format("Hash: par inserido no cesto de h(%d) = %d mod 2^%d = %d.",
                g.getId(), g.getId(), hash.getGlobalDepth(), hash.hash(g.getId())));
        Set<String> nt = TermExtractor.nameTerms(g.getName());
        Set<String> gt = TermExtractor.genreTerms(g.getGenres());
        for (String t : nt) byName.add(t, g.getId());
        for (String t : gt) byGenre.add(t, g.getId());
        trace.add("Lista invertida de nomes: id incluído nos termos " + nt + ".");
        trace.add("Lista invertida de gêneros: id incluído em " + gt + ".");
        return g.getId();
    }

    /** READ por id usando a árvore B+ ou o hash. */
    public Game read(int id, IndexType via) throws IOException {
        trace.clear();
        long addr = locate(id, via);
        if (addr < 0) {
            return null;
        }
        Game g = data.readAt(addr);
        if (g == null || g.getId() != id) {
            throw new IllegalStateException("Índice incoerente: o endereço " + addr + " não contém o id " + id
                    + ". Use a opção de reconstruir os índices.");
        }
        trace.add("Arquivo de dados: 1 acesso direto ao endereço " + addr + " (sem varredura).");
        return g;
    }

    /**
     * UPDATE. Localiza pelo índice escolhido. Se o registro mudar de tamanho, ele vai
     * para o fim do arquivo e o novo endereço é gravado na árvore B+ e no hash. As listas
     * invertidas recebem só a diferença de termos (sai dos termos antigos, entra nos novos).
     */
    public boolean update(Game novo, IndexType via) throws IOException {
        trace.clear();
        long addr = locate(novo.getId(), via);
        if (addr < 0) {
            return false;
        }
        Game antigo = data.readAt(addr);
        long novoAddr = data.updateAt(addr, novo);
        if (novoAddr == addr) {
            trace.add("Arquivo de dados: mesmo tamanho, registro sobrescrito no endereço " + addr + ".");
            trace.add("Árvore B+ e Hash: endereço não mudou, nada a alterar.");
        } else {
            trace.add("Arquivo de dados: tamanho mudou; lápide no endereço " + addr
                    + " e registro novo no endereço " + novoAddr + ".");
            tree.updateValue(novo.getId(), novoAddr);
            hash.updateValue(novo.getId(), novoAddr);
            trace.add("Árvore B+ e Hash: endereço do id " + novo.getId() + " trocado para " + novoAddr + ".");
        }
        syncTerms(byName, novo.getId(), TermExtractor.nameTerms(antigo.getName()),
                TermExtractor.nameTerms(novo.getName()), "nomes");
        syncTerms(byGenre, novo.getId(), TermExtractor.genreTerms(antigo.getGenres()),
                TermExtractor.genreTerms(novo.getGenres()), "gêneros");
        return true;
    }

    /** DELETE: lápide no arquivo de dados e remoção do id em todos os índices. */
    public boolean delete(int id, IndexType via) throws IOException {
        trace.clear();
        long addr = locate(id, via);
        if (addr < 0) {
            return false;
        }
        Game antigo = data.readAt(addr);
        data.deleteAt(addr);
        trace.add("Arquivo de dados: lápide marcada no endereço " + addr + ".");
        tree.delete(id);
        trace.add("Árvore B+: id removido da folha (com redistribuição/fusão se o nó ficou abaixo do mínimo).");
        hash.delete(id);
        trace.add("Hash: par removido do cesto " + hash.getLastBucket() + ".");
        Set<String> nt = TermExtractor.nameTerms(antigo.getName());
        Set<String> gt = TermExtractor.genreTerms(antigo.getGenres());
        for (String t : nt) byName.remove(t, id);
        for (String t : gt) byGenre.remove(t, id);
        trace.add("Listas invertidas: id retirado de " + nt + " e de " + gt + ".");
        return true;
    }

    private void syncTerms(InvertedList list, int id, Set<String> antes, Set<String> depois, String nome)
            throws IOException {
        List<String> saiu = new ArrayList<>(), entrou = new ArrayList<>();
        for (String t : antes) {
            if (!depois.contains(t)) {
                list.remove(t, id);
                saiu.add(t);
            }
        }
        for (String t : depois) {
            if (!antes.contains(t)) {
                list.add(t, id);
                entrou.add(t);
            }
        }
        trace.add(saiu.isEmpty() && entrou.isEmpty()
                ? "Lista invertida de " + nome + ": termos iguais, nada a alterar."
                : "Lista invertida de " + nome + ": saiu de " + saiu + ", entrou em " + entrou + ".");
    }

    /** Endereço do id pelo índice pedido (B+ ou hash), anotando o caminho no trace. */
    public long locate(int id, IndexType via) throws IOException {
        long addr;
        if (via == IndexType.HASH) {
            addr = hash.search(id);
            trace.add(String.format("Hash: h(%d) = %d mod 2^%d = %d -> cesto no endereço %d "
                            + "(profundidade local %d) -> %s.", id, id, hash.getGlobalDepth(), hash.getLastHash(),
                    hash.getLastBucket(), hash.getLastLocalDepth(),
                    addr >= 0 ? "endereço " + addr : "id não encontrado"));
        } else {
            addr = tree.search(id);
            trace.add("Árvore B+: " + tree.getPagesRead() + " páginas lidas da raiz até a folha -> "
                    + (addr >= 0 ? "endereço " + addr : "id não encontrado") + ".");
        }
        return addr;
    }

    // ---------------------------------------------------------------
    // Pesquisa com as listas invertidas
    // ---------------------------------------------------------------

    /**
     * Ids dos jogos que têm TODOS os termos do nome e TODOS os gêneros pedidos (E lógico).
     * Qualquer um dos dois textos pode ser vazio; se os dois forem informados, as duas
     * listas invertidas são usadas na mesma pesquisa e o resultado é a interseção.
     * Os gêneros são separados por ';'.
     */
    public List<Integer> searchInverted(String nameQuery, String genreQuery) throws IOException {
        trace.clear();
        Set<String> nt = TermExtractor.nameTerms(nameQuery);
        Set<String> gt = TermExtractor.genreTerms(genreQuery == null || genreQuery.isBlank()
                ? List.of() : List.of(genreQuery.split(";")));
        if (nt.isEmpty() && gt.isEmpty()) {
            trace.add("Nenhum termo válido na consulta.");
            return new ArrayList<>();
        }
        List<List<Integer>> listas = new ArrayList<>();
        for (String t : nt) {
            List<Integer> ids = byName.get(t);
            trace.add(String.format("Lista de nomes  ['%s']: %d id(s), %d bloco(s) lido(s).", t, ids.size(),
                    byName.getBlocksRead()));
            listas.add(ids);
        }
        for (String t : gt) {
            List<Integer> ids = byGenre.get(t);
            trace.add(String.format("Lista de gêneros['%s']: %d id(s), %d bloco(s) lido(s).", t, ids.size(),
                    byGenre.getBlocksRead()));
            listas.add(ids);
        }
        // Interseção começando pela menor lista: o conjunto parcial nunca passa do tamanho dela.
        listas.sort((a, b) -> Integer.compare(a.size(), b.size()));
        Set<Integer> resultado = new HashSet<>(listas.get(0));
        for (int i = 1; i < listas.size() && !resultado.isEmpty(); i++) {
            resultado.retainAll(new HashSet<>(listas.get(i)));
        }
        List<Integer> ordenado = new ArrayList<>(resultado);
        Collections.sort(ordenado);
        if (listas.size() > 1) {
            trace.add("Interseção das " + listas.size() + " listas: " + ordenado.size() + " jogo(s).");
        }
        return ordenado;
    }

    /** Lê o registro de um id vindo da lista invertida (endereço obtido pela árvore B+). */
    public Game readById(int id) throws IOException {
        long addr = tree.search(id);
        return addr < 0 ? null : data.readAt(addr);
    }

    /** Busca por intervalo de ids nas folhas encadeadas da árvore B+. */
    public List<Game> readRange(int from, int to, int limit) throws IOException {
        trace.clear();
        List<long[]> pares = tree.range(from, to, limit);
        trace.add("Árvore B+: desceu até a folha do id " + from + " e seguiu as folhas encadeadas; "
                + tree.getPagesRead() + " páginas lidas no total.");
        List<Game> out = new ArrayList<>();
        for (long[] p : pares) {
            out.add(data.readAt(p[1]));
        }
        return out;
    }

    public Map<String, Integer> genres() throws IOException {
        return byGenre.termsWithCounts();
    }

    // ---------------------------------------------------------------
    // Informações e verificação de coerência
    // ---------------------------------------------------------------

    public List<String> info() throws IOException {
        List<String> out = new ArrayList<>();
        int[] t = tree.stats();
        int[] h = hash.stats();
        out.add(String.format("Árvore B+ (arvoreBMais.db, %d bytes): ordem %d, altura %d, %d nós internos, "
                        + "%d folhas, %d chaves, página de %d bytes",
                new File(path("arvoreBMais.db")).length(), order, t[0], t[1], t[2], t[3], t[4]));
        out.add(String.format("Hash estendido (hashDiretorio.db + hashCestos.db): profundidade global p = %d, "
                        + "%d entradas no diretório, %d cestos, %d pares, maior cesto com %d de %d",
                h[0], h[1], h[2], h[3], h[4], h[5]));
        out.add(String.format("  capacidade do cesto X = 2%% de %d (base inicial) = %d pares", initialBase,
                bucketCapacity));
        out.add(String.format("Lista invertida de nomes (listaInvertidaNome.db, %d bytes): %d termos, "
                + "blocos de %d ids", byName.fileLength(), byName.termCount(), byName.getBlockCapacity()));
        out.add(String.format("Lista invertida de gêneros (listaInvertidaGenero.db, %d bytes): %d termos, "
                + "blocos de %d ids", byGenre.fileLength(), byGenre.termCount(), byGenre.getBlockCapacity()));
        return out;
    }

    /**
     * Confere se os quatro índices batem exatamente com o arquivo de dados.
     * Retorna a lista de problemas (vazia se estiver tudo coerente).
     */
    public List<String> checkConsistency() throws IOException {
        List<String> problemas = new ArrayList<>();
        Map<Integer, Long> esperado = new HashMap<>();
        Map<String, Set<Integer>> nomes = new HashMap<>(), generos = new HashMap<>();
        data.forEachValidWithAddress((addr, g) -> {
            if (esperado.put(g.getId(), addr) != null) problemas.add("id repetido nos dados: " + g.getId());
            for (String s : TermExtractor.nameTerms(g.getName()))
                nomes.computeIfAbsent(s, k -> new HashSet<>()).add(g.getId());
            for (String s : TermExtractor.genreTerms(g.getGenres()))
                generos.computeIfAbsent(s, k -> new HashSet<>()).add(g.getId());
        });
        Map<Integer, Long> naArvore = new TreeMap<>();
        tree.forEach(naArvore::put);
        Map<Integer, Long> noHash = new HashMap<>();
        hash.forEach(noHash::put);
        if (!naArvore.equals(esperado)) problemas.add("Árvore B+ difere do arquivo de dados");
        if (!noHash.equals(esperado)) problemas.add("Hash difere do arquivo de dados");
        String e = tree.checkInvariants();
        if (e != null) problemas.add("Árvore B+: " + e);
        e = hash.checkInvariants();
        if (e != null) problemas.add("Hash: " + e);
        if (!sameLists(byName, nomes)) problemas.add("Lista invertida de nomes difere dos dados");
        if (!sameLists(byGenre, generos)) problemas.add("Lista invertida de gêneros difere dos dados");
        return problemas;
    }

    private static boolean sameLists(InvertedList list, Map<String, Set<Integer>> esperado) throws IOException {
        Map<String, Integer> termos = list.termsWithCounts();
        if (!termos.keySet().equals(esperado.keySet())) return false;
        for (Map.Entry<String, Set<Integer>> en : esperado.entrySet()) {
            List<Integer> ids = list.get(en.getKey());
            if (ids.size() != en.getValue().size() || !new HashSet<>(ids).equals(en.getValue())) return false;
        }
        return true;
    }

    public List<String> getTrace() { return trace; }
    public GameFile data() { return data; }
    public int getOrder() { return order; }
    public int getBucketCapacity() { return bucketCapacity; }

    // ---------------------------------------------------------------
    // Arquivos e meta
    // ---------------------------------------------------------------

    private String path(String name) {
        return new File(dir, name).getPath();
    }

    private boolean allFilesExist() {
        for (String n : new String[]{"arvoreBMais.db", "hashDiretorio.db", "hashCestos.db",
                "listaInvertidaNome.db", "listaInvertidaGenero.db"}) {
            if (!new File(dir, n).isFile()) return false;
        }
        return true;
    }

    /** Apaga os arquivos de índice (usado quando a base é recriada do zero). */
    public static void deleteIndexFiles(String indexDir) {
        File d = new File(indexDir);
        for (String n : new String[]{"arvoreBMais.db", "hashDiretorio.db", "hashCestos.db",
                "listaInvertidaNome.db", "listaInvertidaGenero.db", "indices.meta"}) {
            new File(d, n).delete();
        }
    }

    /** {fechado corretamente (1/0), ordem, capacidade do cesto, base inicial} ou null. */
    private int[] readMeta() {
        File f = new File(dir, "indices.meta");
        if (!f.isFile()) return null;
        try (DataInputStream in = new DataInputStream(new FileInputStream(f))) {
            if (in.readInt() != META_VERSION) return null;
            int clean = in.readInt();
            int ord = in.readInt();
            int cap = in.readInt();
            int base = in.readInt();
            metaLength = in.readLong();
            metaCrc = in.readLong();
            return new int[]{clean, ord, cap, base};
        } catch (IOException e) {
            return null;
        }
    }

    private long metaLength = -1;
    private long metaCrc = -1;

    private boolean metaMatchesData() throws IOException {
        File f = new File(dataPath);
        return f.length() == metaLength && crc(f) == metaCrc;
    }

    private void writeMeta(boolean clean) throws IOException {
        File f = new File(dataPath);
        try (DataOutputStream out = new DataOutputStream(new FileOutputStream(new File(dir, "indices.meta")))) {
            out.writeInt(META_VERSION);
            out.writeInt(clean ? 1 : 0);
            out.writeInt(order);
            out.writeInt(bucketCapacity);
            out.writeInt(initialBase);
            out.writeLong(clean ? f.length() : -1);
            out.writeLong(clean ? crc(f) : -1);
        }
    }

    private static long crc(File f) throws IOException {
        CRC32 c = new CRC32();
        byte[] buf = new byte[1 << 16];
        try (BufferedInputStream in = new BufferedInputStream(new FileInputStream(f))) {
            int n;
            while ((n = in.read(buf)) > 0) c.update(buf, 0, n);
        }
        return c.getValue();
    }
}
