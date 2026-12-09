package file;

import model.Game;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Responsável pela "Carga da base de dados": lê o arquivo steam.csv e entrega
 * cada linha, já convertida em {@link Game}, para quem vai gravá-la.
 *
 * As colunas são localizadas pelo NOME no cabeçalho, então o carregador aceita
 * tanto o CSV original do Kaggle (18 colunas: appid,name,release_date,english,
 * developer,publisher,...,genres,...,positive_ratings,negative_ratings,...,price)
 * quanto o CSV exportado pelo próprio programa (opção 8: appid,name,developer,
 * release_date,genres,price,positive_ratings,negative_ratings).
 */
public class CsvLoader {

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final String[] COLUNAS = {"appid", "name", "developer", "release_date", "genres",
            "price", "positive_ratings", "negative_ratings"};

    /** Destino de cada registro lido. Retorna false quando o registro foi recusado (id repetido). */
    @FunctionalInterface
    public interface RecordSink {
        boolean accept(Game game) throws IOException;
    }

    /**
     * Lê o CSV e entrega cada jogo ao {@code sink}.
     * @return {carregados, recusados por id repetido, linhas inválidas}
     */
    public static int[] load(String csvPath, RecordSink sink) throws IOException {
        int loaded = 0, recusados = 0, skipped = 0;

        try (BufferedReader reader = new BufferedReader(new FileReader(csvPath, java.nio.charset.StandardCharsets.UTF_8))) {
            String headerLine = reader.readLine();
            if (headerLine == null) {
                throw new IOException("CSV vazio: " + csvPath);
            }
            Map<String, Integer> col = new HashMap<>();
            List<String> header = CsvParser.parseLine(headerLine.replace("﻿", ""));
            for (int i = 0; i < header.size(); i++) {
                col.put(header.get(i).trim().toLowerCase(), i);
            }
            for (String c : COLUNAS) {
                if (!col.containsKey(c)) {
                    throw new IOException("O CSV não tem a coluna \"" + c + "\".");
                }
            }
            int minCampos = col.values().stream().max(Integer::compare).orElse(0) + 1;

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                List<String> f = CsvParser.parseLine(line);
                if (f.size() < minCampos) {
                    skipped++;
                    continue;
                }
                Game game;
                try {
                    game = toGame(f, col);
                } catch (Exception ex) {
                    skipped++;
                    continue;
                }
                if (sink.accept(game)) {
                    loaded++;
                    if (loaded % 5000 == 0) {
                        System.out.println("  ... " + loaded + " registros carregados");
                    }
                } else {
                    recusados++;
                }
            }
        }
        System.out.println("Carga concluída: " + loaded + " registros carregados, " + recusados
                + " recusados por id repetido, " + skipped + " linhas inválidas.");
        return new int[]{loaded, recusados, skipped};
    }

    private static Game toGame(List<String> f, Map<String, Integer> col) {
        int appid = Integer.parseInt(f.get(col.get("appid")).trim());
        String name = f.get(col.get("name"));
        LocalDate releaseDate;
        try {
            releaseDate = LocalDate.parse(f.get(col.get("release_date")).trim(), DATE_FMT);
        } catch (Exception e) {
            releaseDate = LocalDate.of(1970, 1, 1);
        }
        String developer = f.get(col.get("developer"));
        String generos = f.get(col.get("genres"));
        List<String> genres = generos.isBlank() ? new ArrayList<>() : new ArrayList<>(Arrays.asList(generos.split(";")));
        int positiveRatings = parseIntSafe(f.get(col.get("positive_ratings")));
        int negativeRatings = parseIntSafe(f.get(col.get("negative_ratings")));
        float price = parseFloatSafe(f.get(col.get("price")));

        return new Game(appid, name, developer, releaseDate, genres, price, positiveRatings, negativeRatings);
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    private static float parseFloatSafe(String s) {
        try { return Float.parseFloat(s.trim()); } catch (Exception e) { return 0f; }
    }
}
