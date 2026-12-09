import file.CsvExporter;
import file.CsvLoader;
import compress.CompressionService;
import file.GameFile;
import index.IndexedGameRepository;
import index.IndexedGameRepository.IndexType;
import model.Game;
import search.PatternSearchService;
import sort.ExternalSort;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Scanner;
import java.util.Set;

/**
 * Algoritmos e Estruturas de Dados III (PUC Minas)
 * TP1 (CRUD sequencial + ordenação externa), TP2 (CRUD com índices: Árvore B+,
 * Hashing Estendido e listas invertidas) e TP3 (compactação e casamento de padrões).
 * Tema escolhido: base de dados de jogos da Steam (dataset "Steam Store Games").
 *
 * Menu principal (uso pelo terminal), conforme especificado no enunciado:
 *   1) Carga da base de dados (CSV -> arquivo binário)
 *   2) Ler um registro por id
 *   3) Atualizar um registro
 *   4) Deletar um registro
 *   5) Ordenação Externa (intercalação balanceada, com nº de caminhos e
 *      nº máximo de registros em memória primária)
 *
 * Opções da Etapa 3:
 *   9) Compactar a base (Huffman e LZW), comparando ganho e tempo
 *  10) Descompactar uma versão X da compactação (substitui o arquivo de dados)
 *  11) Casamento de padrões (KMP e Boyer-Moore) em um campo ou no arquivo inteiro
 *
 * Etapa 2 (indexação): as opções 2, 3 e 4 passam a usar os índices, e o usuário
 * escolhe em cada operação qual índice será usado (Árvore B+, Hash ou Lista invertida):
 *   12) Inserir novo registro (C do CRUD)
 *  13) Pesquisar com as listas invertidas (nome e/ou gênero na mesma busca)
 *  14) Informações e verificação de coerência dos índices
 *  15) Reconstruir os índices (com a ordem da árvore B+ escolhida)
 */
public class Main {

    private static final String CSV_PATH;
    private static final String BIN_PATH;
    private static final String SORTED_PATH;
    private static final String INDEX_DIR;
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE;

    private static final Scanner sc = new Scanner(System.in);

    /** Serviço da Etapa 3 que executa Huffman e LZW sobre o arquivo de dados. */
    private static final CompressionService COMPRESSAO = new CompressionService();

    static {
        // Os caminhos são resolvidos a partir da pasta do PROJETO (onde ficam
        // as pastas "out" e "data"), e não do diretório de onde o comando
        // "java" foi chamado (cwd). Isso evita o problema de o programa
        // criar/procurar "data/..." em um lugar inesperado quando o usuário
        // roda "java -cp out Main" de outra pasta.
        File projectRoot = resolveProjectRoot();
        CSV_PATH = new File(projectRoot, "data/steam.csv").getPath();
        BIN_PATH = new File(projectRoot, "data/steam.bin").getPath();
        SORTED_PATH = new File(projectRoot, "data/steam_ordenado.bin").getPath();
        INDEX_DIR = new File(projectRoot, "data/indices").getPath();
    }

    /** Arquivo de dados + índices (Etapa 2). Fica aberto durante toda a execução. */
    private static IndexedGameRepository repo;

    /**
     * Descobre a pasta raiz do projeto (a pasta que contém "out" e "data")
     * a partir da localização real do .class em execução, e não do
     * diretório de trabalho atual (user.dir).
     */
    private static File resolveProjectRoot() {
        try {
            Path codeLocation = Path.of(
                    Main.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            // codeLocation costuma ser a pasta "out" (quando rodado com -cp out)
            // ou um .jar dentro da pasta raiz do projeto.
            File codeDir = codeLocation.toFile();
            if (!codeDir.isDirectory()) {
                codeDir = codeDir.getParentFile(); // caso esteja rodando a partir de um .jar
            }
            File parent = codeDir.getParentFile();
            return parent != null ? parent : new File(".");
        } catch (URISyntaxException | NullPointerException e) {
            // Fallback: usa o diretório de trabalho atual.
            return new File(".");
        }
    }

    public static void main(String[] args) throws IOException {
        new File(BIN_PATH).getParentFile().mkdirs();

        System.out.println("=========================================================");
        System.out.println(" AED III - Jogos da Steam (CRUD indexado, Compactação, Padrões)");
        System.out.println("=========================================================");
        System.out.println("Pasta de dados em uso : " + new File(BIN_PATH).getParentFile().getAbsolutePath());
        System.out.println("Arquivo CSV esperado  : " + new File(CSV_PATH).getAbsolutePath());
        System.out.println("Arquivo binário (.bin): " + new File(BIN_PATH).getAbsolutePath());
        System.out.println("Índices               : " + new File(INDEX_DIR).getAbsolutePath());

        repo = IndexedGameRepository.open(BIN_PATH, INDEX_DIR, System.out);

        boolean sair = false;
        while (!sair) {
            exibirMenu();
            String opcao = linha().trim();
            try {
                GameFile gameFile = repo.data();
                switch (opcao) {
                    case "1" -> carregarBase();
                    case "2" -> lerRegistro();
                    case "3" -> atualizarRegistro();
                    case "4" -> deletarRegistro();
                    case "5" -> ordenacaoExterna(gameFile);
                    case "6" -> estatisticas(gameFile);
                    case "7" -> listarAmostra(gameFile);
                    case "8" -> exportarParaCsv();
                    case "9" -> compactarBase();
                    case "10" -> descompactarBase();
                    case "11" -> casamentoDePadroes();
                    case "12" -> inserirRegistro();
                    case "13" -> pesquisarListasInvertidas();
                    case "14" -> informacoesIndices();
                    case "15" -> reconstruirIndices();
                    case "0" -> sair = true;
                    default -> System.out.println("Opção inválida.");
                }
            } catch (Exception e) {
                // Um erro numa operação não derruba o programa: mostra a mensagem e volta ao menu.
                System.out.println("Erro: " + e.getMessage());
            }
        }
        repo.close();
        System.out.println("Encerrando. Até mais!");
    }

    private static void exibirMenu() {
        System.out.println();
        System.out.println("------------------------- Base --------------------------");
        System.out.println(" 1 - Carregar base de dados (CSV -> binário)");
        System.out.println("------------- CRUD com índices (Etapa 2) ----------------");
        System.out.println(" 2 - Ler registro        (Árvore B+, Hash ou Lista invertida)");
        System.out.println(" 3 - Atualizar registro  (Árvore B+, Hash ou Lista invertida)");
        System.out.println(" 4 - Deletar registro    (Árvore B+, Hash ou Lista invertida)");
        System.out.println("12 - Inserir registro    (confere o id na Árvore B+ ou no Hash)");
        System.out.println("13 - Pesquisar com as listas invertidas (nome e/ou gênero)");
        System.out.println("14 - Informações e verificação dos índices");
        System.out.println("15 - Reconstruir os índices (ordem da Árvore B+)");
        System.out.println("------------- Sequencial e ordenação (Etapa 1) ----------");
        System.out.println(" 5 - Ordenação Externa");
        System.out.println(" 6 - Estatísticas do arquivo");
        System.out.println(" 7 - Listar amostra de registros");
        System.out.println(" 8 - Exportar um arquivo .bin para .csv");
        System.out.println("------------- Compactação e padrões (Etapa 3) -----------");
        System.out.println(" 9 - Compactar a base de dados (Huffman e LZW)");
        System.out.println("10 - Descompactar uma versão da base de dados");
        System.out.println("11 - Casamento de padrões (KMP e Boyer-Moore)");
        System.out.println(" 0 - Sair");
        System.out.print("Escolha uma opção: ");
    }

    // ---------------------------------------------------------------

    private static void carregarBase() throws IOException {
        File csv = new File(CSV_PATH);
        if (!csv.exists()) {
            System.out.println("Arquivo CSV não encontrado em: " + csv.getAbsolutePath());
            System.out.print("Informe o caminho do CSV: ");
            String path = linha().trim();
            csv = new File(path);
            if (!csv.exists()) {
                System.out.println("Arquivo não encontrado. Operação cancelada.");
                return;
            }
        }
        System.out.println("1 - Recriar a base do zero (apaga o arquivo de dados e reconstrói os índices)");
        System.out.println("2 - Acrescentar o CSV à base atual (cada id é conferido na Árvore B+)");
        int modo = lerInt("Escolha: ");
        System.out.println("Carregando " + csv.getPath() + " ...");
        long inicio = System.currentTimeMillis();
        if (modo == 1) {
            repo.close();
            Set<Integer> vistos = new HashSet<>();
            try (GameFile novo = new GameFile(BIN_PATH)) {
                novo.truncate();
                // O id é chave primária: só a 1ª linha de cada id entra na base.
                CsvLoader.load(csv.getPath(), g -> vistos.add(g.getId()) && novo.create(g) > 0);
            }
            repo = IndexedGameRepository.open(BIN_PATH, INDEX_DIR, System.out, true);
        } else if (modo == 2) {
            // Cada inserção passa pelo CRUD indexado: o id é procurado na Árvore B+ antes de gravar.
            CsvLoader.load(csv.getPath(), g -> repo.create(g, IndexType.BPLUS) > 0);
        } else {
            System.out.println("Opção inválida.");
            return;
        }
        System.out.println("Tempo de carga: " + (System.currentTimeMillis() - inicio) + " ms");
    }

    // ---------------------------------------------------------------
    // Etapa 2 - CRUD com índices
    // ---------------------------------------------------------------

    /** Pergunta qual índice usar e devolve a escolha (null se inválida). */
    private static IndexType escolherIndice(String operacao) {
        System.out.println("Qual índice usar para " + operacao + "?");
        System.out.println("  1 - Árvore B+          (busca pelo id)");
        System.out.println("  2 - Hashing Estendido  (busca pelo id)");
        System.out.println("  3 - Lista invertida    (busca por termos do nome e/ou gênero)");
        return switch (lerInt("Índice: ")) {
            case 1 -> IndexType.BPLUS;
            case 2 -> IndexType.HASH;
            case 3 -> IndexType.INVERTED;
            default -> {
                System.out.println("Opção inválida.");
                yield null;
            }
        };
    }

    private static void mostrarTrace(IndexType via, long inicioNs) {
        System.out.printf("[Operação feita com: %s | %.3f ms]%n", via.label, (System.nanoTime() - inicioNs) / 1e6);
        for (String linha : repo.getTrace()) {
            System.out.println("  > " + linha);
        }
    }

    private static void lerRegistro() throws IOException {
        System.out.println("Qual índice usar para a leitura?");
        System.out.println("  1 - Árvore B+          (busca pelo id)");
        System.out.println("  2 - Árvore B+          (intervalo de ids, pelas folhas encadeadas)");
        System.out.println("  3 - Hashing Estendido  (busca pelo id)");
        System.out.println("  4 - Lista invertida    (busca por termos do nome e/ou gênero)");
        int escolha = lerInt("Índice: ");
        if (escolha == 4) {
            List<Integer> ids = buscarPorListaInvertida();
            mostrarResultados(ids, 20);
            return;
        }
        if (escolha == 2) {
            int de = lerInt("Id inicial: ");
            int ate = lerInt("Id final: ");
            int limite = lerInt("Máximo de registros a mostrar: ");
            long t0 = System.nanoTime();
            List<Game> jogos = repo.readRange(de, ate, Math.max(1, limite));
            mostrarTrace(IndexType.BPLUS, t0);
            for (Game g : jogos) System.out.println("  " + g);
            System.out.println(jogos.size() + " registro(s).");
            return;
        }
        if (escolha != 1 && escolha != 3) {
            System.out.println("Opção inválida.");
            return;
        }
        IndexType via = escolha == 1 ? IndexType.BPLUS : IndexType.HASH;
        int id = lerInt("Informe o id (appid) do jogo: ");
        long t0 = System.nanoTime();
        Game g = repo.read(id, via);
        mostrarTrace(via, t0);
        if (g == null) {
            System.out.println("Registro não encontrado (id=" + id + ").");
        } else {
            System.out.println("Encontrado:");
            System.out.println("  " + g);
        }
    }

    /**
     * Para atualizar ou deletar pela lista invertida: pesquisa pelos termos, mostra os
     * resultados e o usuário escolhe um id entre eles. Retorna o id escolhido ou -1.
     */
    private static int escolherIdPelaListaInvertida() throws IOException {
        List<Integer> ids = buscarPorListaInvertida();
        if (ids.isEmpty()) {
            System.out.println("Nenhum jogo encontrado.");
            return -1;
        }
        mostrarResultados(ids, 20);
        int id = lerInt("Informe o id escolhido entre os resultados: ");
        if (!ids.contains(id)) {
            System.out.println("Esse id não está entre os resultados da pesquisa.");
            return -1;
        }
        return id;
    }

    private static void atualizarRegistro() throws IOException {
        IndexType via = escolherIndice("localizar o registro");
        if (via == null) return;
        int id;
        IndexType localizar = via;
        if (via == IndexType.INVERTED) {
            id = escolherIdPelaListaInvertida();
            if (id < 0) return;
            localizar = IndexType.BPLUS; // a lista dá o id; o endereço vem da árvore B+
        } else {
            id = lerInt("Informe o id (appid) do jogo a atualizar: ");
        }
        Game atual = repo.read(id, localizar);
        if (atual == null) {
            System.out.println("Registro não encontrado (id=" + id + "). Nada a atualizar.");
            return;
        }
        System.out.println("Registro atual: " + atual);
        System.out.println("Informe os novos valores (ENTER para manter o valor atual).");
        Game atualizado = lerCampos(id, atual);

        long t0 = System.nanoTime();
        boolean ok = repo.update(atualizado, localizar);
        mostrarTrace(via, t0);
        if (via == IndexType.INVERTED) {
            System.out.println("  > (id escolhido pela lista invertida; endereço obtido pela Árvore B+)");
        }
        System.out.println(ok ? "Registro atualizado com sucesso." : "Falha ao atualizar.");
        if (ok) System.out.println("  " + repo.read(id, IndexType.BPLUS));
    }

    private static void deletarRegistro() throws IOException {
        IndexType via = escolherIndice("localizar o registro");
        if (via == null) return;
        int id;
        IndexType localizar = via;
        if (via == IndexType.INVERTED) {
            id = escolherIdPelaListaInvertida();
            if (id < 0) return;
            localizar = IndexType.BPLUS;
        } else {
            id = lerInt("Informe o id (appid) do jogo a deletar: ");
        }
        long t0 = System.nanoTime();
        boolean ok = repo.delete(id, localizar);
        mostrarTrace(via, t0);
        if (via == IndexType.INVERTED) {
            System.out.println("  > (id escolhido pela lista invertida; endereço obtido pela Árvore B+)");
        }
        System.out.println(ok ? "Registro removido (lápide marcada e índices atualizados)." : "Registro não encontrado.");
    }

    private static void inserirRegistro() throws IOException {
        System.out.println("Qual índice usar para conferir se o id já existe?");
        System.out.println("  1 - Árvore B+");
        System.out.println("  2 - Hashing Estendido");
        int e = lerInt("Índice: ");
        if (e != 1 && e != 2) {
            System.out.println("Opção inválida.");
            return;
        }
        IndexType via = e == 1 ? IndexType.BPLUS : IndexType.HASH;
        String idStr = lerStringOpcional("Id (ENTER para gerar automaticamente): ", "");
        int id = 0;
        if (!idStr.isBlank()) {
            try {
                id = Integer.parseInt(idStr.trim());
            } catch (NumberFormatException ex) {
                System.out.println("Id inválido.");
                return;
            }
            if (id <= 0) {
                System.out.println("O id deve ser positivo.");
                return;
            }
        }
        Game vazio = new Game(id, "", "", LocalDate.now(), new ArrayList<>(), 0f, 0, 0);
        Game novo = lerCampos(id, vazio);
        Integer pos = lerIntOpcional("Avaliações positivas [0]: ");
        Integer neg = lerIntOpcional("Avaliações negativas [0]: ");
        novo.setPositiveRatings(pos == null ? 0 : pos);
        novo.setNegativeRatings(neg == null ? 0 : neg);
        if (novo.getName() == null || novo.getName().isBlank()) {
            System.out.println("O nome não pode ser vazio.");
            return;
        }

        long t0 = System.nanoTime();
        int gravado = repo.create(novo, via);
        mostrarTrace(via, t0);
        if (gravado < 0) {
            System.out.println("Inserção recusada: o id " + novo.getId() + " já existe.");
        } else {
            System.out.println("Registro inserido com id " + gravado + ":");
            System.out.println("  " + novo);
        }
    }

    /** Lê nome, desenvolvedora, data, gêneros e preço (ENTER mantém o valor de {@code base}). */
    private static Game lerCampos(int id, Game base) {
        String name = lerStringOpcional("Nome [" + base.getName() + "]: ", base.getName());
        String developer = lerStringOpcional("Desenvolvedora [" + base.getDeveloper() + "]: ", base.getDeveloper());

        String dataStr = lerStringOpcional(
                "Data de lançamento (aaaa-mm-dd) [" + base.getReleaseDate() + "]: ", null);
        LocalDate releaseDate = base.getReleaseDate();
        if (dataStr != null) {
            try {
                releaseDate = LocalDate.parse(dataStr.trim(), DATE_FMT);
            } catch (Exception e) {
                System.out.println("Data inválida, mantendo " + releaseDate + ".");
            }
        }

        String genresStr = lerStringOpcional(
                "Gêneros separados por ';' [" + String.join(";", base.getGenres()) + "]: ", null);
        List<String> genres = base.getGenres();
        if (genresStr != null) {
            genres = new ArrayList<>();
            for (String g : genresStr.split(";")) {
                if (!g.isBlank()) genres.add(g.trim());
            }
        }

        Float price = lerFloatOpcional("Preço [" + base.getPrice() + "]: ");
        float finalPrice = price != null ? price : base.getPrice();

        return new Game(id, name, developer, releaseDate, genres,
                finalPrice, base.getPositiveRatings(), base.getNegativeRatings());
    }

    /** Pede os termos do nome e os gêneros e pesquisa nas duas listas invertidas. */
    private static List<Integer> buscarPorListaInvertida() throws IOException {
        System.out.println("Deixe em branco o que não quiser usar. Os termos são combinados com E.");
        String nome = lerStringOpcional("Termos do nome: ", "");
        String genero = lerStringOpcional("Gêneros (separados por ';'): ", "");
        long t0 = System.nanoTime();
        List<Integer> ids = repo.searchInverted(nome, genero);
        mostrarTrace(IndexType.INVERTED, t0);
        return ids;
    }

    private static void mostrarResultados(List<Integer> ids, int limite) throws IOException {
        System.out.println(ids.size() + " jogo(s) encontrado(s)"
                + (ids.size() > limite ? "; mostrando os " + limite + " primeiros" : "")
                + " (endereços obtidos pela Árvore B+):");
        for (int i = 0; i < Math.min(limite, ids.size()); i++) {
            System.out.println("  " + repo.readById(ids.get(i)));
        }
    }

    private static void pesquisarListasInvertidas() throws IOException {
        Map<String, Integer> generos = repo.genres();
        System.out.println("Gêneros na lista invertida (gênero: nº de jogos):");
        StringBuilder sb = new StringBuilder("  ");
        int col = 0;
        for (Map.Entry<String, Integer> e : generos.entrySet()) {
            String item = e.getKey() + ": " + e.getValue();
            if (col + item.length() > 90) {
                System.out.println(sb);
                sb = new StringBuilder("  ");
                col = 0;
            }
            sb.append(item).append(" | ");
            col += item.length() + 3;
        }
        System.out.println(sb);
        List<Integer> ids = buscarPorListaInvertida();
        mostrarResultados(ids, 20);
    }

    private static void informacoesIndices() throws IOException {
        System.out.println("Estrutura dos índices:");
        for (String linha : repo.info()) {
            System.out.println("  " + linha);
        }
        System.out.println("Verificando a coerência entre o arquivo de dados e os índices...");
        List<String> problemas = repo.checkConsistency();
        if (problemas.isEmpty()) {
            System.out.println("  OK: Árvore B+, Hash e as duas listas invertidas batem com o arquivo de dados.");
        } else {
            for (String p : problemas) System.out.println("  PROBLEMA: " + p);
        }

        // Comparação de tempo: os mesmos ids lidos de três formas.
        List<Integer> todos = new ArrayList<>();
        repo.data().forEachValidWithAddress((addr, g) -> todos.add(g.getId()));
        if (todos.isEmpty()) return;
        Random rnd = new Random(7);
        int n = 20;
        int[] ids = new int[n];
        for (int i = 0; i < n; i++) ids[i] = todos.get(rnd.nextInt(todos.size()));
        System.out.println("Comparação: leitura dos mesmos " + n + " ids aleatórios");
        for (int id : ids) { // aquecimento da JVM, para não medir a compilação do código dos índices
            repo.read(id, IndexType.BPLUS);
            repo.read(id, IndexType.HASH);
        }
        long t0 = System.nanoTime();
        for (int id : ids) repo.data().read(id);
        double seq = (System.nanoTime() - t0) / 1e6;
        t0 = System.nanoTime();
        for (int id : ids) repo.read(id, IndexType.BPLUS);
        double arv = (System.nanoTime() - t0) / 1e6;
        t0 = System.nanoTime();
        for (int id : ids) repo.read(id, IndexType.HASH);
        double has = (System.nanoTime() - t0) / 1e6;
        System.out.printf("  Varredura sequencial (TP1): %10.2f ms%n", seq);
        System.out.printf("  Árvore B+                 : %10.2f ms%n", arv);
        System.out.printf("  Hashing Estendido         : %10.2f ms%n", has);
    }

    private static void reconstruirIndices() throws IOException {
        Integer ordem = lerIntOpcional("Ordem da Árvore B+ (máximo de filhos por nó, mínimo 3) ["
                + repo.getOrder() + "]: ");
        int m = ordem == null ? repo.getOrder() : ordem;
        if (m < 3) {
            System.out.println("A ordem deve ser pelo menos 3.");
            return;
        }
        System.out.print("Recalcular a capacidade do cesto (2% da base atual)? Atual: "
                + repo.getBucketCapacity() + " (s/n): ");
        boolean recalcular = linha().trim().toLowerCase().startsWith("s");
        System.out.println("Reconstruindo os índices a partir do arquivo de dados...");
        IndexedGameRepository.printRebuild(repo.rebuild(m, recalcular), System.out);
        for (String linha : repo.info()) {
            System.out.println("  " + linha);
        }
    }

    private static void ordenacaoExterna(GameFile gameFile) throws IOException {
        int numeroCaminhos = lerInt("Número de caminhos (arquivos temporários, mínimo 2): ");
        int maxRegistros = lerInt("Número máximo de registros ordenados em memória primária: ");

        String destPath = SORTED_PATH;
        System.out.println("Executando ordenação externa (intercalação balanceada)...");
        long inicio = System.currentTimeMillis();
        ExternalSort.sort(gameFile, destPath, numeroCaminhos, maxRegistros);
        long fim = System.currentTimeMillis();
        System.out.println("Ordenação concluída em " + (fim - inicio) + " ms.");
        System.out.println("Arquivo ordenado gerado em: " + destPath);

        System.out.print("Deseja passar a usar o arquivo ordenado nas próximas operações de CRUD? (s/n): ");
        String resp = linha().trim().toLowerCase();
        if (resp.startsWith("s")) {
            repo.close();
            File original = new File(BIN_PATH);
            File ordenado = new File(destPath);
            original.delete();
            ordenado.renameTo(original);
            System.out.println("Arquivo binário principal substituído pela versão ordenada e compactada.");
            // Os registros mudaram de endereço: os índices são reconstruídos.
            repo = IndexedGameRepository.open(BIN_PATH, INDEX_DIR, System.out);
        }
    }

    private static void estatisticas(GameFile gameFile) throws IOException {
        int[] stats = gameFile.stats();
        System.out.println("Registros válidos : " + stats[0]);
        System.out.println("Registros removidos: " + stats[1]);
        System.out.println("Último id utilizado: " + gameFile.getLastId());
        System.out.println("Tamanho do arquivo : " + gameFile.length() + " bytes");
    }

    /**
     * Exporta um arquivo binário (.bin) qualquer - por exemplo o
     * "steam_ordenado.bin" gerado pela Ordenação Externa - de volta para
     * um arquivo .csv, contendo os campos da entidade Game.
     * Abre o .bin em uma GameFile própria e independente da usada pelo menu,
     * então funciona mesmo que o usuário não tenha trocado o arquivo
     * principal pelo arquivo ordenado.
     */
    private static void exportarParaCsv() throws IOException {
        System.out.print("Caminho do arquivo .bin a exportar [" + SORTED_PATH + "]: ");
        String binPath = linha().trim();
        if (binPath.isBlank()) binPath = SORTED_PATH;

        File binFile = new File(binPath);
        if (!binFile.exists()) {
            System.out.println("Arquivo não encontrado: " + binFile.getAbsolutePath());
            return;
        }

        String csvPadrao = binPath.endsWith(".bin")
                ? binPath.substring(0, binPath.length() - 4) + ".csv"
                : binPath + ".csv";
        System.out.print("Caminho do .csv de saída [" + csvPadrao + "]: ");
        String csvPath = linha().trim();
        if (csvPath.isBlank()) csvPath = csvPadrao;

        try (GameFile origem = new GameFile(binFile.getPath())) {
            int total = CsvExporter.export(origem, csvPath);
            System.out.println("Exportação concluída: " + total + " registros gravados em "
                    + new File(csvPath).getAbsolutePath());
        }
    }

    private static void listarAmostra(GameFile gameFile) throws IOException {
        int limite = lerInt("Quantos registros deseja listar (a partir do início do arquivo)? ");
        int[] count = {0};
        gameFile.forEachValid(g -> {
            if (count[0] < limite) {
                System.out.println("  " + g);
                count[0]++;
            }
        });
    }

    // ---------------------------------------------------------------
    // Etapa 3 - Compressão de dados
    // ---------------------------------------------------------------

    /**
     * Compacta o arquivo de dados com Huffman e LZW. Cada execução cria uma nova
     * versão X, com os arquivos "nomeArquivoNomeAlgoritmoCompressaoX", e mostra
     * ganho/perda, tempo de cada algoritmo e qual deles foi melhor.
     */
    private static void compactarBase() throws IOException {
        File dados = new File(BIN_PATH);
        if (!dados.exists() || dados.length() == 0) {
            System.out.println("Não há arquivo de dados para compactar. Carregue a base primeiro (opção 1).");
            return;
        }
        System.out.println("Compactando " + dados.getName() + " (" + dados.length() + " bytes) com Huffman e LZW...");
        try {
            CompressionService.printCompressionReport(COMPRESSAO.compress(dados));
            System.out.println("Integridade verificada: a descompressão de cada algoritmo reproduz o arquivo original.");
        } catch (IllegalStateException e) {
            System.out.println("Erro na compactação: " + e.getMessage());
        }
    }

    /**
     * Descompacta a versão X informada pelo usuário e SUBSTITUI o arquivo de dados
     * pelo resultado, mostrando o tempo de cada algoritmo e qual foi mais rápido.
     */
    private static void descompactarBase() throws IOException {
        File dados = new File(BIN_PATH);
        List<Integer> versoes = COMPRESSAO.availableVersions(dados);
        if (versoes.isEmpty()) {
            System.out.println("Nenhuma versão compactada encontrada. Use a opção 9 para compactar.");
            return;
        }
        System.out.println("Versões disponíveis: " + versoes);
        int versao = lerInt("Informe a versão X que deseja descompactar: ");
        if (!versoes.contains(versao)) {
            System.out.println("A versão " + versao + " não existe.");
            return;
        }
        System.out.print("Isso SUBSTITUIRÁ o arquivo de dados atual (" + dados.getName() + "). Continuar? (s/n): ");
        if (!linha().trim().toLowerCase().startsWith("s")) {
            System.out.println("Operação cancelada.");
            return;
        }

        repo.close(); // libera o arquivo de dados para poder ser substituído
        try {
            CompressionService.printDecompressionReport(COMPRESSAO.decompress(dados, versao));
            System.out.println("Arquivo de dados substituído pela versão " + versao + " descompactada.");
        } catch (IllegalArgumentException | IllegalStateException e) {
            System.out.println("Erro na descompactação: " + e.getMessage());
        } finally {
            // Se o conteúdo do arquivo mudou, os índices são reconstruídos ao reabrir.
            repo = IndexedGameRepository.open(BIN_PATH, INDEX_DIR, System.out);
        }
    }

    // ---------------------------------------------------------------
    // Etapa 3 - Casamento de padrões
    // ---------------------------------------------------------------

    /**
     * Busca um padrão (texto) em um campo dos registros ou no arquivo binário inteiro,
     * usando KMP e Boyer-Moore, e compara os dois algoritmos.
     */
    private static void casamentoDePadroes() throws IOException {
        File dados = new File(BIN_PATH);
        if (!dados.exists() || dados.length() == 0) {
            System.out.println("Não há arquivo de dados para pesquisar. Carregue a base primeiro (opção 1).");
            return;
        }

        System.out.println("Onde buscar o padrão?");
        System.out.println("  1 - Nome do jogo");
        System.out.println("  2 - Desenvolvedora");
        System.out.println("  3 - Gêneros");
        System.out.println("  4 - Arquivo binário inteiro (bytes)");
        PatternSearchService.Field campo;
        switch (lerInt("Escolha: ")) {
            case 1 -> campo = PatternSearchService.Field.NAME;
            case 2 -> campo = PatternSearchService.Field.DEVELOPER;
            case 3 -> campo = PatternSearchService.Field.GENRES;
            case 4 -> campo = PatternSearchService.Field.WHOLE_FILE;
            default -> {
                System.out.println("Opção inválida.");
                return;
            }
        }

        System.out.print("Padrão a procurar: ");
        String padrao = linha();
        if (padrao.isEmpty()) {
            System.out.println("O padrão não pode ser vazio.");
            return;
        }

        boolean ignorarCaixa = false;
        if (campo != PatternSearchService.Field.WHOLE_FILE) {
            System.out.print("Ignorar maiúsculas/minúsculas? (s/n): ");
            ignorarCaixa = linha().trim().toLowerCase().startsWith("s");
        } else {
            System.out.println("(No arquivo inteiro a comparação é exata, byte a byte.)");
        }

        PatternSearchService.printReport(campo, padrao,
                PatternSearchService.search(BIN_PATH, campo, padrao, ignorarCaixa));
    }

    // ---------------------------------------------------------------
    // Auxiliares de leitura do console
    // ---------------------------------------------------------------

    /**
     * Lê uma linha do console. Se a entrada acabar (EOF, ex.: Ctrl+Z ou entrada
     * redirecionada de um arquivo), fecha os arquivos corretamente e encerra.
     */
    private static String linha() {
        if (!sc.hasNextLine()) {
            try {
                if (repo != null) repo.close();
            } catch (IOException e) {
                System.out.println("Erro ao fechar os arquivos: " + e.getMessage());
            }
            System.out.println();
            System.out.println("Fim da entrada. Encerrando.");
            System.exit(0);
        }
        return sc.nextLine();
    }

    private static int lerInt(String prompt) {
        while (true) {
            System.out.print(prompt);
            String s = linha().trim();
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                System.out.println("Valor inválido, informe um número inteiro.");
            }
        }
    }

    private static String lerStringOpcional(String prompt, String defaultIfBlank) {
        System.out.print(prompt);
        String s = linha();
        if (s == null || s.isBlank()) {
            return defaultIfBlank;
        }
        return s;
    }

    private static Integer lerIntOpcional(String prompt) {
        System.out.print(prompt);
        String s = linha();
        if (s == null || s.isBlank()) return null;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            System.out.println("Valor inválido, usando o padrão.");
            return null;
        }
    }

    private static Float lerFloatOpcional(String prompt) {
        System.out.print(prompt);
        String s = linha();
        if (s == null || s.isBlank()) return null;
        try {
            return Float.parseFloat(s.trim());
        } catch (NumberFormatException e) {
            System.out.println("Valor inválido, mantendo o anterior.");
            return null;
        }
    }
}
