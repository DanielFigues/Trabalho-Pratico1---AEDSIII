package index;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Árvore B+ em disco usada como índice primário: chave = id do jogo,
 * valor = endereço (posição da lápide) do registro no arquivo de dados.
 *
 * <h2>Por que B+ (e não B ou B*)</h2>
 * <ul>
 *   <li>Todos os pares (id, endereço) ficam nas <b>folhas</b>, e as folhas são
 *       <b>encadeadas</b>. Isso permite percorrer os ids em ordem e responder buscas
 *       por <b>intervalo</b> (ex.: ids de 10 a 500) lendo folhas vizinhas, sem voltar
 *       à raiz. Na árvore B os pares ficam espalhados pelos nós internos e o percurso
 *       em ordem precisa de recursão por toda a árvore.</li>
 *   <li>Os nós internos guardam só chaves e ponteiros (sem endereços de dados), então
 *       cabem mais filhos por página e a árvore fica mais baixa.</li>
 *   <li>Toda busca termina numa folha: o custo é sempre a altura da árvore, previsível.</li>
 *   <li>A B* melhora a ocupação dos nós (2/3 cheios, divisão de 2 em 3), mas exige
 *       redistribuição com irmãos a cada inserção, o que complica o código sem mudar a
 *       ordem de grandeza da altura para ~27 mil registros.</li>
 * </ul>
 *
 * <h2>Ordem</h2>
 * A ordem {@code m} é parametrizada e gravada no cabeçalho do arquivo. Seguimos a
 * definição de Knuth: cada nó tem no máximo {@code m} filhos e {@code m-1} chaves,
 * e todo nó que não é a raiz tem no mínimo {@code ceil(m/2)-1} chaves.
 *
 * <h2>Formato do arquivo</h2>
 * <pre>
 * [cabeçalho 32 bytes] int ordem | long endereço da raiz | long 1ª página livre | int nº de chaves
 * [página]            byte tipo (0 interna, 1 folha, 2 livre) | int n |
 *                     int chaves[m-1] | long ponteiros[m]
 * </pre>
 * Na folha, {@code ponteiros[i]} é o endereço do registro da chave {@code chaves[i]} e
 * {@code ponteiros[m-1]} é a próxima folha. No nó interno, {@code ponteiros[0..n]} são
 * os filhos: o filho {@code i} tem as chaves menores que {@code chaves[i]} e o filho
 * {@code i+1} as maiores ou iguais. Páginas liberadas por fusões entram numa lista de
 * páginas livres e são reaproveitadas.
 */
public class BPlusTree implements AutoCloseable {

    private static final int HEADER_SIZE = 32;
    private static final byte INTERNAL = 0;
    private static final byte LEAF = 1;
    private static final byte FREE = 2;
    private static final long NONE = -1L;

    private final RandomAccessFile raf;
    private final int order;     // m: máximo de filhos
    private final int maxKeys;   // m - 1
    private final int minKeys;   // ceil(m/2) - 1 (nós que não são a raiz)
    private final int pageSize;

    private long root;
    private long freeHead;
    private int size;

    /** Páginas lidas na última operação (mostrado no menu para ilustrar o custo). */
    private int pagesRead;
    /** Indica que a última inserção encontrou a chave já existente. */
    private boolean duplicate;

    /** Nó em memória. Os vetores têm uma posição a mais para o estouro antes da divisão. */
    private final class Node {
        long addr;
        boolean leaf;
        int n;
        final int[] keys = new int[order];
        final long[] ptrs = new long[order + 1];
        long next = NONE;
    }

    private BPlusTree(RandomAccessFile raf, int order) {
        this.raf = raf;
        this.order = order;
        this.maxKeys = order - 1;
        this.minKeys = (order + 1) / 2 - 1;
        this.pageSize = 1 + 4 + 4 * maxKeys + 8 * order;
    }

    /** Cria um arquivo de árvore novo (apaga o anterior, se houver). */
    public static BPlusTree create(String path, int order) throws IOException {
        if (order < 3) {
            throw new IllegalArgumentException("A ordem da árvore B+ deve ser pelo menos 3.");
        }
        File f = new File(path);
        if (f.exists() && !f.delete()) {
            throw new IOException("Não foi possível apagar o índice antigo: " + path);
        }
        BPlusTree t = new BPlusTree(new RandomAccessFile(f, "rw"), order);
        t.freeHead = NONE;
        t.size = 0;
        t.raf.setLength(HEADER_SIZE);
        Node r = t.newNode(true);
        t.root = r.addr;
        t.write(r);
        t.writeHeader();
        return t;
    }

    /** Abre um arquivo de árvore existente; a ordem vem do cabeçalho. */
    public static BPlusTree open(String path) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(path, "rw");
        if (raf.length() < HEADER_SIZE) {
            raf.close();
            throw new IOException("Arquivo de índice B+ inválido: " + path);
        }
        raf.seek(0);
        int order = raf.readInt();
        BPlusTree t = new BPlusTree(raf, order);
        t.root = raf.readLong();
        t.freeHead = raf.readLong();
        t.size = raf.readInt();
        return t;
    }

    public int getOrder() { return order; }
    public int size() { return size; }
    public int getPagesRead() { return pagesRead; }

    // ---------------------------------------------------------------
    // Busca
    // ---------------------------------------------------------------

    /** Retorna o endereço associado ao id, ou -1 se o id não estiver no índice. */
    public long search(int key) throws IOException {
        pagesRead = 0;
        Node node = read(root);
        while (!node.leaf) {
            node = read(node.ptrs[childIndex(node, key)]);
        }
        int pos = findInLeaf(node, key);
        return pos >= 0 ? node.ptrs[pos] : NONE;
    }

    /**
     * Busca por intervalo [from, to] usando o encadeamento das folhas: desce uma vez
     * até a folha de {@code from} e depois só segue os ponteiros "próxima folha".
     * Retorna pares {id, endereço}, no máximo {@code limit}.
     */
    public List<long[]> range(int from, int to, int limit) throws IOException {
        pagesRead = 0;
        List<long[]> out = new ArrayList<>();
        Node node = read(root);
        while (!node.leaf) {
            node = read(node.ptrs[childIndex(node, from)]);
        }
        while (true) {
            for (int i = 0; i < node.n; i++) {
                if (node.keys[i] > to || out.size() >= limit) {
                    return out;
                }
                if (node.keys[i] >= from) {
                    out.add(new long[]{node.keys[i], node.ptrs[i]});
                }
            }
            if (node.next == NONE) {
                return out;
            }
            node = read(node.next);
        }
    }

    // ---------------------------------------------------------------
    // Inserção
    // ---------------------------------------------------------------

    /** Insere (id, endereço). Retorna false se o id já existe (o índice não muda). */
    public boolean insert(int key, long value) throws IOException {
        pagesRead = 0;
        duplicate = false;
        Node r = read(root);
        long[] split = insert(r, key, value);
        if (duplicate) {
            return false;
        }
        if (split != null) {
            // A raiz se dividiu: cria uma nova raiz com a chave promovida.
            Node nr = newNode(false);
            nr.n = 1;
            nr.keys[0] = (int) split[0];
            nr.ptrs[0] = r.addr;
            nr.ptrs[1] = split[1];
            write(nr);
            root = nr.addr;
        }
        size++;
        writeHeader();
        return true;
    }

    /** Retorna null ou {chave promovida, endereço do novo nó à direita}. */
    private long[] insert(Node node, int key, long value) throws IOException {
        if (node.leaf) {
            int pos = lowerBound(node, key);
            if (pos < node.n && node.keys[pos] == key) {
                duplicate = true;
                return null;
            }
            System.arraycopy(node.keys, pos, node.keys, pos + 1, node.n - pos);
            System.arraycopy(node.ptrs, pos, node.ptrs, pos + 1, node.n - pos);
            node.keys[pos] = key;
            node.ptrs[pos] = value;
            node.n++;
            if (node.n <= maxKeys) {
                write(node);
                return null;
            }
            // Folha estourou: metade (arredondada para cima) fica, o resto vai para
            // uma nova folha à direita. A 1ª chave da nova folha sobe como separador.
            int leftN = (node.n + 1) / 2;
            Node right = newNode(true);
            right.n = node.n - leftN;
            System.arraycopy(node.keys, leftN, right.keys, 0, right.n);
            System.arraycopy(node.ptrs, leftN, right.ptrs, 0, right.n);
            right.next = node.next;
            node.next = right.addr;
            node.n = leftN;
            write(right);
            write(node);
            return new long[]{right.keys[0], right.addr};
        }

        int ci = childIndex(node, key);
        Node child = read(node.ptrs[ci]);
        long[] split = insert(child, key, value);
        if (split == null) {
            return null;
        }
        System.arraycopy(node.keys, ci, node.keys, ci + 1, node.n - ci);
        System.arraycopy(node.ptrs, ci + 1, node.ptrs, ci + 2, node.n - ci);
        node.keys[ci] = (int) split[0];
        node.ptrs[ci + 1] = split[1];
        node.n++;
        if (node.n <= maxKeys) {
            write(node);
            return null;
        }
        // Nó interno estourou: a chave do meio SOBE (não fica em nenhum dos dois lados).
        int mid = node.n / 2;
        Node right = newNode(false);
        right.n = node.n - mid - 1;
        System.arraycopy(node.keys, mid + 1, right.keys, 0, right.n);
        System.arraycopy(node.ptrs, mid + 1, right.ptrs, 0, right.n + 1);
        int promoted = node.keys[mid];
        node.n = mid;
        write(right);
        write(node);
        return new long[]{promoted, right.addr};
    }

    // ---------------------------------------------------------------
    // Atualização do endereço (registro mudou de lugar no arquivo de dados)
    // ---------------------------------------------------------------

    public boolean updateValue(int key, long newValue) throws IOException {
        pagesRead = 0;
        Node node = read(root);
        while (!node.leaf) {
            node = read(node.ptrs[childIndex(node, key)]);
        }
        int pos = findInLeaf(node, key);
        if (pos < 0) {
            return false;
        }
        node.ptrs[pos] = newValue;
        write(node);
        return true;
    }

    // ---------------------------------------------------------------
    // Remoção (com redistribuição e fusão)
    // ---------------------------------------------------------------

    public boolean delete(int key) throws IOException {
        pagesRead = 0;
        Node r = read(root);
        if (!delete(r, key)) {
            return false;
        }
        // Se a raiz interna ficou sem chaves, o único filho vira a nova raiz.
        if (!r.leaf && r.n == 0) {
            long newRoot = r.ptrs[0];
            free(r.addr);
            root = newRoot;
        }
        size--;
        writeHeader();
        return true;
    }

    private boolean delete(Node node, int key) throws IOException {
        if (node.leaf) {
            int pos = findInLeaf(node, key);
            if (pos < 0) {
                return false;
            }
            System.arraycopy(node.keys, pos + 1, node.keys, pos, node.n - pos - 1);
            System.arraycopy(node.ptrs, pos + 1, node.ptrs, pos, node.n - pos - 1);
            node.n--;
            write(node);
            return true;
        }
        int ci = childIndex(node, key);
        Node child = read(node.ptrs[ci]);
        if (!delete(child, key)) {
            return false;
        }
        if (child.n < minKeys) {
            fixUnderflow(node, ci, child);
        }
        return true;
    }

    /**
     * O filho {@code ci} ficou com menos chaves que o mínimo. Primeiro tenta pegar uma
     * chave emprestada de um irmão (esquerdo, depois direito) que tenha sobra; se nenhum
     * tiver, junta o filho com um irmão.
     */
    private void fixUnderflow(Node parent, int ci, Node child) throws IOException {
        Node left = ci > 0 ? read(parent.ptrs[ci - 1]) : null;
        Node right = ci < parent.n ? read(parent.ptrs[ci + 1]) : null;

        if (left != null && left.n > minKeys) {
            borrowFromLeft(parent, ci, child, left);
        } else if (right != null && right.n > minKeys) {
            borrowFromRight(parent, ci, child, right);
        } else if (left != null) {
            merge(parent, ci - 1, left, child);
        } else {
            merge(parent, ci, child, right);
        }
        write(parent);
    }

    private void borrowFromLeft(Node parent, int ci, Node child, Node left) throws IOException {
        if (child.leaf) {
            System.arraycopy(child.keys, 0, child.keys, 1, child.n);
            System.arraycopy(child.ptrs, 0, child.ptrs, 1, child.n);
            child.keys[0] = left.keys[left.n - 1];
            child.ptrs[0] = left.ptrs[left.n - 1];
            parent.keys[ci - 1] = child.keys[0];
        } else {
            System.arraycopy(child.keys, 0, child.keys, 1, child.n);
            System.arraycopy(child.ptrs, 0, child.ptrs, 1, child.n + 1);
            child.keys[0] = parent.keys[ci - 1];
            child.ptrs[0] = left.ptrs[left.n];
            parent.keys[ci - 1] = left.keys[left.n - 1];
        }
        left.n--;
        child.n++;
        write(left);
        write(child);
    }

    private void borrowFromRight(Node parent, int ci, Node child, Node right) throws IOException {
        if (child.leaf) {
            child.keys[child.n] = right.keys[0];
            child.ptrs[child.n] = right.ptrs[0];
            System.arraycopy(right.keys, 1, right.keys, 0, right.n - 1);
            System.arraycopy(right.ptrs, 1, right.ptrs, 0, right.n - 1);
            parent.keys[ci] = right.keys[0];
        } else {
            child.keys[child.n] = parent.keys[ci];
            child.ptrs[child.n + 1] = right.ptrs[0];
            parent.keys[ci] = right.keys[0];
            System.arraycopy(right.keys, 1, right.keys, 0, right.n - 1);
            System.arraycopy(right.ptrs, 1, right.ptrs, 0, right.n);
        }
        child.n++;
        right.n--;
        write(right);
        write(child);
    }

    /** Junta {@code right} (filho i+1) em {@code left} (filho i) e tira o separador i do pai. */
    private void merge(Node parent, int i, Node left, Node right) throws IOException {
        if (left.leaf) {
            System.arraycopy(right.keys, 0, left.keys, left.n, right.n);
            System.arraycopy(right.ptrs, 0, left.ptrs, left.n, right.n);
            left.n += right.n;
            left.next = right.next;
        } else {
            left.keys[left.n] = parent.keys[i];
            System.arraycopy(right.keys, 0, left.keys, left.n + 1, right.n);
            System.arraycopy(right.ptrs, 0, left.ptrs, left.n + 1, right.n + 1);
            left.n += 1 + right.n;
        }
        System.arraycopy(parent.keys, i + 1, parent.keys, i, parent.n - i - 1);
        System.arraycopy(parent.ptrs, i + 2, parent.ptrs, i + 1, parent.n - i - 1);
        parent.n--;
        write(left);
        free(right.addr);
    }

    // ---------------------------------------------------------------
    // Percursos e informações
    // ---------------------------------------------------------------

    /** Percorre todos os pares (id, endereço) em ordem crescente de id, pelas folhas. */
    public void forEach(java.util.function.BiConsumer<Integer, Long> action) throws IOException {
        Node node = read(root);
        while (!node.leaf) {
            node = read(node.ptrs[0]);
        }
        while (true) {
            for (int i = 0; i < node.n; i++) {
                action.accept(node.keys[i], node.ptrs[i]);
            }
            if (node.next == NONE) {
                return;
            }
            node = read(node.next);
        }
    }

    /** {altura, nós internos, folhas, chaves, tamanho da página em bytes}. */
    public int[] stats() throws IOException {
        int height = 1;
        Node node = read(root);
        while (!node.leaf) {
            node = read(node.ptrs[0]);
            height++;
        }
        int internals = 0, leaves = 0;
        ArrayDeque<Long> fila = new ArrayDeque<>();
        fila.add(root);
        while (!fila.isEmpty()) {
            Node x = read(fila.poll());
            if (x.leaf) {
                leaves++;
            } else {
                internals++;
                for (int i = 0; i <= x.n; i++) {
                    fila.add(x.ptrs[i]);
                }
            }
        }
        return new int[]{height, internals, leaves, size, pageSize};
    }

    /**
     * Confere todas as regras da árvore (usado nos testes). Retorna null se estiver
     * tudo certo, ou a descrição do primeiro problema encontrado.
     */
    public String checkInvariants() throws IOException {
        List<Node> leaves = new ArrayList<>();
        String err = check(read(root), Long.MIN_VALUE, Long.MAX_VALUE, true, 1, new int[]{-1}, leaves);
        if (err != null) {
            return err;
        }
        int count = 0;
        for (int i = 0; i < leaves.size(); i++) {
            count += leaves.get(i).n;
            long expectedNext = i + 1 < leaves.size() ? leaves.get(i + 1).addr : NONE;
            if (leaves.get(i).next != expectedNext) {
                return "encadeamento das folhas quebrado na folha " + leaves.get(i).addr;
            }
        }
        return count == size ? null : "nº de chaves (" + count + ") difere do cabeçalho (" + size + ")";
    }

    private String check(Node node, long lo, long hi, boolean isRoot, int depth,
                         int[] leafDepth, List<Node> leaves) throws IOException {
        if (node.n > maxKeys) return "nó " + node.addr + " com chaves demais";
        if (!isRoot && node.n < minKeys) return "nó " + node.addr + " com menos chaves que o mínimo";
        for (int i = 0; i < node.n; i++) {
            if (node.keys[i] < lo || node.keys[i] >= hi) return "chave fora do intervalo no nó " + node.addr;
            if (i > 0 && node.keys[i - 1] >= node.keys[i]) return "chaves fora de ordem no nó " + node.addr;
        }
        if (node.leaf) {
            if (leafDepth[0] == -1) leafDepth[0] = depth;
            if (leafDepth[0] != depth) return "folhas em profundidades diferentes";
            leaves.add(node);
            return null;
        }
        if (isRoot && node.n == 0) return "raiz interna sem chaves";
        for (int i = 0; i <= node.n; i++) {
            long cLo = i == 0 ? lo : node.keys[i - 1];
            long cHi = i == node.n ? hi : node.keys[i];
            String e = check(read(node.ptrs[i]), cLo, cHi, false, depth + 1, leafDepth, leaves);
            if (e != null) return e;
        }
        return null;
    }

    // ---------------------------------------------------------------
    // Auxiliares de busca dentro do nó
    // ---------------------------------------------------------------

    /** Índice do filho a seguir: quantidade de chaves &lt;= key. */
    private static int childIndex(Node node, int key) {
        int lo = 0, hi = node.n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (node.keys[mid] <= key) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** Primeira posição com chave &gt;= key. */
    private static int lowerBound(Node node, int key) {
        int lo = 0, hi = node.n;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (node.keys[mid] < key) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    private static int findInLeaf(Node node, int key) {
        int pos = lowerBound(node, key);
        return pos < node.n && node.keys[pos] == key ? pos : -1;
    }

    // ---------------------------------------------------------------
    // E/S de páginas
    // ---------------------------------------------------------------

    private Node newNode(boolean leaf) throws IOException {
        Node node = new Node();
        node.leaf = leaf;
        if (freeHead != NONE) {
            // Reaproveita uma página liberada: o 1º ponteiro dela aponta para a próxima livre.
            node.addr = freeHead;
            raf.seek(freeHead + 1 + 4 + 4L * maxKeys);
            freeHead = raf.readLong();
        } else {
            node.addr = raf.length();
            raf.setLength(node.addr + pageSize);
        }
        return node;
    }

    private void free(long addr) throws IOException {
        ByteBuffer bb = ByteBuffer.allocate(pageSize);
        bb.put(FREE);
        bb.putInt(0);
        bb.position(1 + 4 + 4 * maxKeys);
        bb.putLong(freeHead);
        raf.seek(addr);
        raf.write(bb.array());
        freeHead = addr;
    }

    private Node read(long addr) throws IOException {
        pagesRead++;
        byte[] page = new byte[pageSize];
        raf.seek(addr);
        raf.readFully(page);
        ByteBuffer bb = ByteBuffer.wrap(page);
        Node node = new Node();
        node.addr = addr;
        byte type = bb.get();
        if (type == FREE) {
            throw new IOException("Índice B+ corrompido: página livre " + addr + " está na árvore.");
        }
        node.leaf = type == LEAF;
        node.n = bb.getInt();
        for (int i = 0; i < maxKeys; i++) {
            node.keys[i] = bb.getInt();
        }
        for (int i = 0; i < order; i++) {
            node.ptrs[i] = bb.getLong();
        }
        if (node.leaf) {
            node.next = node.ptrs[order - 1];
        }
        return node;
    }

    private void write(Node node) throws IOException {
        ByteBuffer bb = ByteBuffer.allocate(pageSize);
        bb.put(node.leaf ? LEAF : INTERNAL);
        bb.putInt(node.n);
        for (int i = 0; i < maxKeys; i++) {
            bb.putInt(i < node.n ? node.keys[i] : 0);
        }
        for (int i = 0; i < order; i++) {
            long p;
            if (node.leaf) {
                p = i == order - 1 ? node.next : (i < node.n ? node.ptrs[i] : NONE);
            } else {
                p = i <= node.n ? node.ptrs[i] : NONE;
            }
            bb.putLong(p);
        }
        raf.seek(node.addr);
        raf.write(bb.array());
    }

    private void writeHeader() throws IOException {
        raf.seek(0);
        raf.writeInt(order);
        raf.writeLong(root);
        raf.writeLong(freeHead);
        raf.writeInt(size);
    }

    @Override
    public void close() throws IOException {
        raf.close();
    }
}
