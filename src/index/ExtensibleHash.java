package index;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.util.function.BiConsumer;

/**
 * Hashing Estendido em disco, usado como segundo índice primário:
 * chave = id do jogo, valor = endereço do registro no arquivo de dados.
 *
 * <h2>Campo indexado: id</h2>
 * O id (appid da Steam) é a chave primária: é único, é inteiro (a função
 * {@code h(k) = k mod 2^p} se aplica direto, sem converter string em número) e é o
 * campo usado em toda leitura, atualização e remoção do CRUD. Um índice hash só
 * responde busca por igualdade, que é exatamente o que essas operações precisam.
 *
 * <h2>Estrutura</h2>
 * Dois arquivos:
 * <pre>
 * diretório: int p (profundidade global) | long endereçoDoCesto[2^p]
 * cestos:    int capacidade X | [cesto] int profundidade local | int n |
 *                                       (int id, long endereço) × X
 * </pre>
 * {@code h(k) = k mod 2^p} são os {@code p} bits menos significativos do id, e
 * {@code diretório[h(k)]} aponta o cesto onde o id está (ou deve entrar).
 * Cada cesto guarda até X pares; X é calculado como 2% do tamanho inicial da base
 * (ver {@link index.IndexedGameRepository}).
 *
 * <h2>Cesto cheio</h2>
 * Se a profundidade local do cesto é igual à global, o diretório dobra (p+1) e a
 * nova metade aponta para os mesmos cestos da metade antiga. Depois o cesto é
 * dividido em dois, com profundidade local + 1: os pares cujo bit de posição
 * "profundidade local" é 0 ficam, os que têm esse bit em 1 vão para o cesto novo,
 * e as entradas do diretório que têm esse bit em 1 passam a apontar para o novo.
 * A inserção é repetida (pode dividir de novo se todos caírem no mesmo lado).
 *
 * <h2>Remoção</h2>
 * O par é retirado do cesto (o último par ocupa o lugar dele). Cestos não são
 * fundidos nem o diretório é reduzido: com uma base que só cresce ou muda pouco,
 * a economia de espaço não compensa a complexidade.
 */
public class ExtensibleHash implements AutoCloseable {

    private static final int MAX_DEPTH = 24;

    private final RandomAccessFile dirFile;
    private final RandomAccessFile bucketFile;
    private final int capacity;
    private final int bucketSize;

    private int globalDepth;
    private long[] directory;

    /** Informações da última operação, para o menu mostrar o caminho percorrido. */
    private int lastHash;
    private long lastBucket;
    private int lastLocalDepth;

    private static final class Bucket {
        long addr;
        int localDepth;
        int n;
        int[] keys;
        long[] values;
    }

    private ExtensibleHash(RandomAccessFile dirFile, RandomAccessFile bucketFile, int capacity) {
        this.dirFile = dirFile;
        this.bucketFile = bucketFile;
        this.capacity = capacity;
        this.bucketSize = 4 + 4 + capacity * (4 + 8);
    }

    /** Cria um hash vazio: p = 0, um único cesto com profundidade local 0. */
    public static ExtensibleHash create(String dirPath, String bucketPath, int capacity) throws IOException {
        if (capacity < 1) {
            throw new IllegalArgumentException("A capacidade do cesto deve ser pelo menos 1.");
        }
        for (String p : new String[]{dirPath, bucketPath}) {
            File f = new File(p);
            if (f.exists() && !f.delete()) {
                throw new IOException("Não foi possível apagar o índice antigo: " + p);
            }
        }
        ExtensibleHash h = new ExtensibleHash(new RandomAccessFile(dirPath, "rw"),
                new RandomAccessFile(bucketPath, "rw"), capacity);
        h.bucketFile.writeInt(capacity);
        Bucket b = h.newBucket(0);
        h.writeBucket(b);
        h.globalDepth = 0;
        h.directory = new long[]{b.addr};
        h.writeDirectory();
        return h;
    }

    public static ExtensibleHash open(String dirPath, String bucketPath) throws IOException {
        RandomAccessFile bf = new RandomAccessFile(bucketPath, "rw");
        bf.seek(0);
        int capacity = bf.readInt();
        RandomAccessFile df = new RandomAccessFile(dirPath, "rw");
        ExtensibleHash h = new ExtensibleHash(df, bf, capacity);
        df.seek(0);
        h.globalDepth = df.readInt();
        h.directory = new long[1 << h.globalDepth];
        for (int i = 0; i < h.directory.length; i++) {
            h.directory[i] = df.readLong();
        }
        return h;
    }

    /** h(k) = k mod 2^p (com p = profundidade global). */
    public int hash(int key) {
        return (int) Math.floorMod((long) key, 1L << globalDepth);
    }

    public int getGlobalDepth() { return globalDepth; }
    public int getCapacity() { return capacity; }
    public int getLastHash() { return lastHash; }
    public long getLastBucket() { return lastBucket; }
    public int getLastLocalDepth() { return lastLocalDepth; }

    // ---------------------------------------------------------------
    // Operações
    // ---------------------------------------------------------------

    /** Retorna o endereço do registro com esse id, ou -1. */
    public long search(int key) throws IOException {
        Bucket b = bucketOf(key);
        int pos = indexOf(b, key);
        return pos >= 0 ? b.values[pos] : -1L;
    }

    /** Insere (id, endereço). Retorna false se o id já existe. */
    public boolean insert(int key, long value) throws IOException {
        while (true) {
            Bucket b = bucketOf(key);
            if (indexOf(b, key) >= 0) {
                return false;
            }
            if (b.n < capacity) {
                b.keys[b.n] = key;
                b.values[b.n] = value;
                b.n++;
                writeBucket(b);
                return true;
            }
            split(b);
        }
    }

    public boolean updateValue(int key, long value) throws IOException {
        Bucket b = bucketOf(key);
        int pos = indexOf(b, key);
        if (pos < 0) {
            return false;
        }
        b.values[pos] = value;
        writeBucket(b);
        return true;
    }

    public boolean delete(int key) throws IOException {
        Bucket b = bucketOf(key);
        int pos = indexOf(b, key);
        if (pos < 0) {
            return false;
        }
        b.n--;
        b.keys[pos] = b.keys[b.n];
        b.values[pos] = b.values[b.n];
        writeBucket(b);
        return true;
    }

    private void split(Bucket b) throws IOException {
        if (b.localDepth == globalDepth) {
            if (globalDepth >= MAX_DEPTH) {
                throw new IllegalStateException("Profundidade máxima do hash atingida.");
            }
            // Dobra o diretório: a entrada i + 2^p aponta para o mesmo cesto que a entrada i.
            long[] dobrado = new long[directory.length * 2];
            System.arraycopy(directory, 0, dobrado, 0, directory.length);
            System.arraycopy(directory, 0, dobrado, directory.length, directory.length);
            directory = dobrado;
            globalDepth++;
        }
        int bit = 1 << b.localDepth;          // bit que passa a separar os dois cestos
        int padrao = hashBits(b.keys[0], b.localDepth); // bits comuns a todos os ids do cesto
        Bucket novo = newBucket(b.localDepth + 1);
        b.localDepth++;

        int fica = 0;
        for (int i = 0; i < b.n; i++) {
            if ((b.keys[i] & bit) != 0) {
                novo.keys[novo.n] = b.keys[i];
                novo.values[novo.n] = b.values[i];
                novo.n++;
            } else {
                b.keys[fica] = b.keys[i];
                b.values[fica] = b.values[i];
                fica++;
            }
        }
        b.n = fica;
        writeBucket(b);
        writeBucket(novo);

        // Entradas do diretório cujos bits baixos são (padrão + bit) passam para o cesto novo.
        int alvo = padrao | bit;
        int passo = 1 << b.localDepth;
        for (int i = alvo; i < directory.length; i += passo) {
            directory[i] = novo.addr;
        }
        writeDirectory();
    }

    /** Os {@code depth} bits menos significativos de {@code key}. */
    private static int hashBits(int key, int depth) {
        return (int) Math.floorMod((long) key, 1L << depth);
    }

    // ---------------------------------------------------------------
    // Percurso e informações
    // ---------------------------------------------------------------

    /** Percorre todos os pares (id, endereço), cesto por cesto. */
    public void forEach(BiConsumer<Integer, Long> action) throws IOException {
        java.util.Set<Long> vistos = new java.util.HashSet<>();
        for (long addr : directory) {
            if (vistos.add(addr)) {
                Bucket b = readBucket(addr);
                for (int i = 0; i < b.n; i++) {
                    action.accept(b.keys[i], b.values[i]);
                }
            }
        }
    }

    /** {profundidade global, entradas do diretório, cestos, pares, maior cesto, capacidade}. */
    public int[] stats() throws IOException {
        java.util.Set<Long> vistos = new java.util.HashSet<>();
        int pares = 0, maior = 0;
        for (long addr : directory) {
            if (vistos.add(addr)) {
                Bucket b = readBucket(addr);
                pares += b.n;
                maior = Math.max(maior, b.n);
            }
        }
        return new int[]{globalDepth, directory.length, vistos.size(), pares, maior, capacity};
    }

    /** Confere as regras do hash estendido (testes). Retorna null se estiver tudo certo. */
    public String checkInvariants() throws IOException {
        for (int i = 0; i < directory.length; i++) {
            Bucket b = readBucket(directory[i]);
            if (b.localDepth > globalDepth) return "profundidade local maior que a global";
            if (b.n > capacity) return "cesto com mais pares que a capacidade";
            int padrao = hashBits(i, b.localDepth);
            // Todas as entradas com os mesmos bits baixos apontam para o mesmo cesto.
            for (int j = padrao; j < directory.length; j += 1 << b.localDepth) {
                if (directory[j] != b.addr) return "diretório inconsistente na entrada " + j;
            }
            for (int k = 0; k < b.n; k++) {
                if (hashBits(b.keys[k], b.localDepth) != padrao) return "id " + b.keys[k] + " no cesto errado";
            }
        }
        return null;
    }

    // ---------------------------------------------------------------
    // E/S
    // ---------------------------------------------------------------

    private Bucket bucketOf(int key) throws IOException {
        lastHash = hash(key);
        Bucket b = readBucket(directory[lastHash]);
        lastBucket = b.addr;
        lastLocalDepth = b.localDepth;
        return b;
    }

    private static int indexOf(Bucket b, int key) {
        for (int i = 0; i < b.n; i++) {
            if (b.keys[i] == key) return i;
        }
        return -1;
    }

    private Bucket newBucket(int localDepth) throws IOException {
        Bucket b = new Bucket();
        b.addr = Math.max(bucketFile.length(), 4);
        b.localDepth = localDepth;
        b.keys = new int[capacity];
        b.values = new long[capacity];
        bucketFile.setLength(b.addr + bucketSize);
        return b;
    }

    private Bucket readBucket(long addr) throws IOException {
        byte[] buf = new byte[bucketSize];
        bucketFile.seek(addr);
        bucketFile.readFully(buf);
        ByteBuffer bb = ByteBuffer.wrap(buf);
        Bucket b = new Bucket();
        b.addr = addr;
        b.localDepth = bb.getInt();
        b.n = bb.getInt();
        b.keys = new int[capacity];
        b.values = new long[capacity];
        for (int i = 0; i < b.n; i++) {
            b.keys[i] = bb.getInt();
            b.values[i] = bb.getLong();
        }
        return b;
    }

    private void writeBucket(Bucket b) throws IOException {
        ByteBuffer bb = ByteBuffer.allocate(bucketSize);
        bb.putInt(b.localDepth);
        bb.putInt(b.n);
        for (int i = 0; i < capacity; i++) {
            bb.putInt(i < b.n ? b.keys[i] : 0);
            bb.putLong(i < b.n ? b.values[i] : -1L);
        }
        bucketFile.seek(b.addr);
        bucketFile.write(bb.array());
    }

    private void writeDirectory() throws IOException {
        ByteBuffer bb = ByteBuffer.allocate(4 + 8 * directory.length);
        bb.putInt(globalDepth);
        for (long addr : directory) {
            bb.putLong(addr);
        }
        dirFile.setLength(0);
        dirFile.seek(0);
        dirFile.write(bb.array());
    }

    @Override
    public void close() throws IOException {
        dirFile.close();
        bucketFile.close();
    }
}
