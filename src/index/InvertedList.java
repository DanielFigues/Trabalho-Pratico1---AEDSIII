package index;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Lista invertida em disco: para cada termo, a lista dos ids dos jogos que têm
 * esse termo. Cada lista invertida fica em <b>um único arquivo</b>, com duas
 * partes misturadas no mesmo arquivo: as entradas do dicionário (uma por termo) e
 * os blocos de ids.
 *
 * <pre>
 * [cabeçalho 16 bytes] int capacidade do bloco | long 1ª entrada do dicionário | int nº de termos
 * [entrada]  long próxima entrada | long 1º bloco | long último bloco | int nº de ids | UTF termo
 * [bloco]    int n | long próximo bloco | int ids[capacidade]
 * </pre>
 *
 * <ul>
 *   <li>As entradas do dicionário formam uma lista encadeada. Ao abrir o arquivo, ela é
 *       percorrida uma vez para montar, em memória, o mapa termo → endereço da entrada
 *       (só o endereço; os ids continuam no disco e são lidos a cada busca).</li>
 *   <li>Os ids de um termo ficam numa sequência de blocos encadeados. A entrada guarda o
 *       último bloco, então uma inserção vai direto ao fim da lista, sem percorrê-la.</li>
 *   <li>Na remoção, o id é procurado bloco a bloco e o último id do bloco ocupa o lugar
 *       dele. Um bloco vazio continua na sequência (é só pulado na leitura).</li>
 *   <li>A lista guarda <b>ids</b>, não endereços: é um índice secundário. O endereço é
 *       obtido depois pela árvore B+ (ou hash). Assim, quando um registro muda de lugar
 *       no arquivo de dados, as listas invertidas não precisam ser alteradas.</li>
 * </ul>
 */
public class InvertedList implements AutoCloseable {

    private static final int HEADER_SIZE = 16;
    private static final long NONE = -1L;

    private final RandomAccessFile raf;
    private final int blockCapacity;
    private final int blockSize;
    private final Map<String, Long> dictionary = new HashMap<>();
    private long dictHead;

    /** Blocos lidos na última busca (mostrado no menu). */
    private int blocksRead;

    private InvertedList(RandomAccessFile raf, int blockCapacity) {
        this.raf = raf;
        this.blockCapacity = blockCapacity;
        this.blockSize = 4 + 8 + 4 * blockCapacity;
    }

    /**
     * Cria o arquivo já com todas as listas (usado ao construir/reconstruir os índices):
     * para cada termo, grava os blocos com os ids e depois a entrada do dicionário.
     */
    public static InvertedList build(String path, int blockCapacity, Map<String, List<Integer>> lists)
            throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeInt(blockCapacity);
        out.writeLong(NONE);
        out.writeInt(0);
        long head = NONE;
        int terms = 0;
        for (Map.Entry<String, List<Integer>> e : new TreeMap<>(lists).entrySet()) {
            List<Integer> ids = e.getValue();
            if (ids.isEmpty()) {
                continue;
            }
            long first = NONE, last = NONE;
            for (int start = 0; start < ids.size(); start += blockCapacity) {
                long addr = out.size();
                int n = Math.min(blockCapacity, ids.size() - start);
                boolean temProximo = start + blockCapacity < ids.size();
                out.writeInt(n);
                out.writeLong(temProximo ? addr + 4 + 8 + 4L * blockCapacity : NONE);
                for (int i = 0; i < blockCapacity; i++) {
                    out.writeInt(i < n ? ids.get(start + i) : 0);
                }
                if (first == NONE) first = addr;
                last = addr;
            }
            long entryAddr = out.size();
            out.writeLong(head);
            out.writeLong(first);
            out.writeLong(last);
            out.writeInt(ids.size());
            out.writeUTF(e.getKey());
            head = entryAddr;
            terms++;
        }
        out.flush();
        byte[] bytes = baos.toByteArray();
        ByteBuffer.wrap(bytes).putLong(4, head).putInt(12, terms);
        Files.write(new File(path).toPath(), bytes);
        return open(path);
    }

    public static InvertedList open(String path) throws IOException {
        byte[] all = Files.readAllBytes(new File(path).toPath());
        ByteBuffer bb = ByteBuffer.wrap(all);
        InvertedList list = new InvertedList(new RandomAccessFile(path, "rw"), bb.getInt(0));
        list.dictHead = bb.getLong(4);
        // Percorre a lista encadeada de entradas do dicionário (lida da cópia em memória do arquivo).
        long addr = list.dictHead;
        while (addr != NONE) {
            int pos = (int) addr;
            long next = bb.getLong(pos);
            int termPos = pos + 8 + 8 + 8 + 4;
            int len = ((all[termPos] & 0xFF) << 8) | (all[termPos + 1] & 0xFF);
            String term = new String(all, termPos + 2, len, StandardCharsets.UTF_8);
            list.dictionary.put(term, addr);
            addr = next;
        }
        return list;
    }

    public int getBlockCapacity() { return blockCapacity; }
    public int getBlocksRead() { return blocksRead; }
    public int termCount() { return dictionary.size(); }

    /** Quantidade de ids do termo (lida da entrada do dicionário), 0 se não existir. */
    public int count(String term) throws IOException {
        Long entry = dictionary.get(term);
        if (entry == null) return 0;
        raf.seek(entry + 24);
        return raf.readInt();
    }

    /** Lista de ids do termo, lendo a sequência de blocos no disco. */
    public List<Integer> get(String term) throws IOException {
        blocksRead = 0;
        List<Integer> ids = new ArrayList<>();
        Long entry = dictionary.get(term);
        if (entry == null) return ids;
        raf.seek(entry + 8);
        long block = raf.readLong();
        byte[] buf = new byte[blockSize];
        while (block != NONE) {
            raf.seek(block);
            raf.readFully(buf);
            blocksRead++;
            ByteBuffer bb = ByteBuffer.wrap(buf);
            int n = bb.getInt();
            long next = bb.getLong();
            for (int i = 0; i < n; i++) ids.add(bb.getInt());
            block = next;
        }
        return ids;
    }

    /** Acrescenta o id à lista do termo (cria o termo se ainda não existir). */
    public void add(String term, int id) throws IOException {
        Long entry = dictionary.get(term);
        if (entry == null) {
            long block = appendBlock(id);
            long addr = raf.length();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeLong(dictHead);
            out.writeLong(block);
            out.writeLong(block);
            out.writeInt(1);
            out.writeUTF(term);
            raf.seek(addr);
            raf.write(baos.toByteArray());
            dictHead = addr;
            dictionary.put(term, addr);
            raf.seek(4);
            raf.writeLong(dictHead);
            raf.writeInt(dictionary.size());
            return;
        }
        raf.seek(entry + 16);
        long last = raf.readLong();
        int count = raf.readInt();
        raf.seek(last);
        int n = raf.readInt();
        if (n < blockCapacity) {
            raf.seek(last + 4 + 8 + 4L * n);
            raf.writeInt(id);
            raf.seek(last);
            raf.writeInt(n + 1);
        } else {
            long novo = appendBlock(id);
            raf.seek(last + 4);
            raf.writeLong(novo);
            raf.seek(entry + 16);
            raf.writeLong(novo);
        }
        raf.seek(entry + 24);
        raf.writeInt(count + 1);
    }

    /** Retira o id da lista do termo. Retorna false se não estava lá. */
    public boolean remove(String term, int id) throws IOException {
        Long entry = dictionary.get(term);
        if (entry == null) return false;
        raf.seek(entry + 8);
        long block = raf.readLong();
        raf.seek(entry + 24);
        int count = raf.readInt();
        byte[] buf = new byte[blockSize];
        while (block != NONE) {
            raf.seek(block);
            raf.readFully(buf);
            ByteBuffer bb = ByteBuffer.wrap(buf);
            int n = bb.getInt();
            long next = bb.getLong();
            for (int i = 0; i < n; i++) {
                if (bb.getInt(12 + 4 * i) == id) {
                    int ultimo = bb.getInt(12 + 4 * (n - 1));
                    raf.seek(block + 12 + 4L * i);
                    raf.writeInt(ultimo);
                    raf.seek(block);
                    raf.writeInt(n - 1);
                    raf.seek(entry + 24);
                    raf.writeInt(count - 1);
                    return true;
                }
            }
            block = next;
        }
        return false;
    }

    /** Termos e quantidade de ids, em ordem alfabética (para mostrar os gêneros, por exemplo). */
    public Map<String, Integer> termsWithCounts() throws IOException {
        Map<String, Integer> out = new TreeMap<>();
        for (String t : dictionary.keySet()) {
            int c = count(t);
            if (c > 0) out.put(t, c);
        }
        return out;
    }

    private long appendBlock(int firstId) throws IOException {
        long addr = raf.length();
        ByteBuffer bb = ByteBuffer.allocate(blockSize);
        bb.putInt(1);
        bb.putLong(NONE);
        bb.putInt(firstId);
        raf.seek(addr);
        raf.write(bb.array());
        return addr;
    }

    public long fileLength() throws IOException {
        return raf.length();
    }

    @Override
    public void close() throws IOException {
        raf.close();
    }
}
