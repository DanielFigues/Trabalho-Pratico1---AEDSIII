# Trabalho Prático II - Algoritmos e Estruturas de Dados III (PUC Minas)
### CRUD indexado com Árvore B+, Hashing Estendido e Listas Invertidas — Base de dados: Jogos da Steam

**Dupla:** Davi Lucas Dias Morais e Daniel Pimenta

Este repositório reúne todas as etapas do trabalho prático. **O foco desta entrega é a Etapa 2
(TP2): CRUD com apoio de índices**, descrita logo abaixo. As etapas anteriores e seguintes
continuam no projeto e estão documentadas no fim deste arquivo:

| Etapa | Conteúdo | Seção |
|-------|----------|-------|
| **TP2 (esta entrega)** | **Árvore B+, Hashing Estendido, duas listas invertidas e CRUD indexado** | [Etapa 2](#etapa-2--indexação-árvore-b-hashing-estendido-e-listas-invertidas) |
| TP1 | Arquivo sequencial (CRUD com lápide) e ordenação externa | [Etapa 1](#etapa-1--arquivo-sequencial-e-ordenação-externa) |
| TP3 | Compactação (Huffman e LZW) e casamento de padrões (KMP e Boyer-Moore) | [Etapa 3](#etapa-3--compactação-e-casamento-de-padrões) |

**Vídeo de apresentação do TP2:** [`docs/video-tp2-aed3.mp4`](docs/video-tp2-aed3.mp4) (3 minutos,
com prints reais da execução).

Tema escolhido: dataset público **"Steam Store Games"** (Kaggle), com ~27 mil
jogos da plataforma Steam (`data/steam.csv`).

## Como compilar e rodar

```bash
javac -d out $(find src -name "*.java")
java -cp out Main
```

No Windows (PowerShell ou cmd):

```
javac -encoding UTF-8 -d out src\Main.java src\model\*.java src\file\*.java src\sort\*.java src\compress\*.java src\search\*.java src\index\*.java src\tests\*.java
java -cp out Main
```

O programa cria/usa o arquivo binário em `data/steam.bin`. Ao escolher a
opção 1 do menu, ele carrega `data/steam.csv` para dentro desse arquivo
binário (é criado automaticamente na primeira execução).

## Etapa 2 — Indexação (Árvore B+, Hashing Estendido e Listas Invertidas)

Todo o CRUD passa a ser feito com apoio de índices (`src/index/`). A classe
`IndexedGameRepository` junta o arquivo de dados e os quatro índices: **toda** alteração no
arquivo de dados (inserir, atualizar, deletar) é aplicada também em **todos** os índices, para
eles ficarem sempre coerentes com os dados. Em cada operação o menu pergunta **qual índice usar**
para localizar o registro, e a saída mostra o que foi feito em cada estrutura.

| Opção | Operação | Índice escolhido pelo usuário |
|-------|----------|-------------------------------|
| 12 | Inserir (C) | Árvore B+ ou Hash (para conferir se o id já existe) |
| 2  | Ler (R) | Árvore B+ (id ou intervalo de ids), Hash (id) ou Lista invertida (termos) |
| 3  | Atualizar (U) | Árvore B+, Hash ou Lista invertida |
| 4  | Deletar (D) | Árvore B+, Hash ou Lista invertida |
| 13 | Pesquisa | As duas listas invertidas, juntas ou separadas |
| 14 | Informações | Estrutura de cada índice, verificação de coerência e comparação de tempo |
| 15 | Reconstruir | Recria os índices com a ordem da Árvore B+ informada |

Os índices ficam em `data/indices/` e são gerados pelo programa (não vão para o git):

| Arquivo | Conteúdo |
|---------|----------|
| `arvoreBMais.db` | Árvore B+: id → endereço do registro no `steam.bin` |
| `hashDiretorio.db`, `hashCestos.db` | Hashing Estendido: id → endereço |
| `listaInvertidaNome.db` | Lista invertida 1: termo do nome → ids |
| `listaInvertidaGenero.db` | Lista invertida 2: gênero → ids |
| `indices.meta` | Ordem da árvore, capacidade do cesto, tamanho e CRC32 do arquivo de dados |

O **endereço** guardado na Árvore B+ e no Hash é a posição da lápide do registro no arquivo de
dados. Com ele, a leitura vai direto ao registro (`GameFile.readAt`), sem varrer o arquivo.

### Árvore B+ (`BPlusTree.java`)

**Escolha: B+**, pelos motivos abaixo.

- Todos os pares (id, endereço) ficam nas **folhas**, e as folhas são **encadeadas**. Isso
  permite percorrer os ids em ordem e fazer busca por **intervalo** (opção 2 → 2): desce uma vez
  até a folha do id inicial e depois só segue a "próxima folha". Na árvore B os pares ficam
  espalhados pelos nós internos e o percurso em ordem precisa visitar a árvore toda.
- Os nós internos têm só chaves e ponteiros, sem endereços de dados. Cabem mais filhos por página
  e a árvore fica mais baixa.
- Toda busca termina numa folha: o custo é sempre a altura da árvore.
- A B* deixa os nós 2/3 cheios (divide 2 nós em 3), mas exige redistribuir com irmãos a cada
  inserção. Para ~27 mil registros a altura não muda de ordem de grandeza, então a complexidade
  extra não compensa.

**Ordem parametrizada:** a ordem `m` é pedida na opção 15 (padrão 64) e gravada no cabeçalho do
arquivo. Definição usada: no máximo `m` filhos e `m-1` chaves por nó, e no mínimo `ceil(m/2)-1`
chaves em todo nó que não é a raiz.

**Formato:** cabeçalho com ordem, endereço da raiz, 1ª página livre e nº de chaves; cada nó é uma
página de tamanho fixo (`1 + 4 + 4(m-1) + 8m` bytes) com tipo, nº de chaves, chaves e ponteiros.
Na folha, o último ponteiro é a próxima folha.

**Operações:** inserção com divisão de folha (a 1ª chave da nova folha sobe como separador) e de
nó interno (a chave do meio sobe); remoção com **redistribuição** (empréstimo de um irmão com
sobra) ou **fusão** com o irmão quando os dois estão no mínimo; páginas liberadas por fusões
vão para uma lista de páginas livres e são reaproveitadas; quando o registro muda de lugar no
arquivo de dados, só o endereço na folha é trocado.

Com a base de 27.075 jogos e ordem 64: altura 3, 26 nós internos e 846 folhas.

### Hashing Estendido (`ExtensibleHash.java`)

- **Campo indexado: id.** É a chave primária (único), é inteiro (a função `h(k) = k mod 2^p` se
  aplica direto, sem converter texto em número) e é o campo usado em toda leitura, atualização e
  remoção. O hash só responde busca por igualdade, que é o que essas operações precisam.
- **Função:** `h(k) = k mod 2^p`, em que `p` é a profundidade global do diretório.
- **Cesto:** guarda até **X pares (id, endereço)**, com **X = 2% do tamanho inicial da base**.
  Com 27.075 registros, X = ⌈541,5⌉ = **542**. X é calculado quando a base é criada e fica
  gravado no arquivo de cestos.
- **Cesto cheio:** se a profundidade local é igual à global, o diretório dobra (p + 1). O cesto é
  dividido em dois com profundidade local + 1, os pares são redistribuídos pelo bit seguinte do id
  e as entradas do diretório com esse bit em 1 passam a apontar para o cesto novo.
- **Remoção:** o par sai do cesto; cestos não são fundidos (simplicidade, e a base muda pouco).

Com a base completa: p = 7 (128 entradas no diretório) e 65 cestos.

### Listas invertidas (`InvertedList.java`, `TermExtractor.java`)

Foram criados **dois arquivos**, um para cada lista invertida:

1. **`listaInvertidaNome.db` — termos do nome do jogo.** O nome é passado para minúsculas, sem
   acentos e separado em palavras. Palavras de uma letra e palavras muito comuns ("the", "of",
   "de"...) são descartadas, porque estariam em milhares de jogos e não ajudam a filtrar. Números
   são mantidos ("Portal **2**"). Ex.: "Counter-Strike: Global Offensive" → `counter`, `strike`,
   `global`, `offensive`.
2. **`listaInvertidaGenero.db` — gêneros.** Cada gênero do campo multivalorado `genres` é um termo
   inteiro (`action`, `free to play`, `early access`...).

**Por que esses campos:** o nome é o campo que o usuário digita para achar um jogo sem saber o id,
e o gênero é o campo multivalorado (lista com separador) da entidade, o caso clássico de lista
invertida. Juntos permitem consultas como *"jogos com 'war' no nome que sejam de Estratégia e
Indie"*.

**Pesquisa:** os termos são combinados com **E** (interseção). É possível usar só nomes, só
gêneros ou **as duas listas na mesma pesquisa**. A interseção começa pela lista menor.

**Formato (um único arquivo por lista):** cabeçalho, entradas do dicionário (termo, 1º bloco,
último bloco, nº de ids, próxima entrada) e blocos de ids encadeados. Ao abrir, o dicionário é
lido uma vez para montar o mapa termo → endereço da entrada; os ids continuam no disco e são lidos
a cada busca. A inserção vai direto ao último bloco do termo. Os blocos têm 8 ids na lista de
nomes (a maioria dos termos aparece em poucos jogos) e 128 na de gêneros (29 termos, alguns com
mais de 10 mil jogos).

As listas guardam **ids, não endereços** (índice secundário): o endereço vem depois da Árvore B+.
Assim, quando um registro muda de lugar no arquivo, as listas invertidas não precisam mudar. Na
atualização, só a diferença de termos é aplicada (o id sai dos termos antigos e entra nos novos).

### Coerência entre dados e índices

- Inserir, atualizar e deletar alteram o arquivo de dados e os quatro índices na mesma operação.
- **Id é chave primária.** A base do repositório tinha cada jogo 3 vezes (81.225 registros para
  27.075 ids). Ao construir os índices, as cópias repetidas recebem lápide e só a 1ª ocorrência
  fica. A carga do CSV (opção 1) também recusa ids repetidos: na recriação, por um conjunto em
  memória; no modo "acrescentar", consultando a Árvore B+ antes de cada inserção.
- Operações que reescrevem o arquivo inteiro (carga, ordenação externa com substituição,
  descompactação) fazem os índices serem reconstruídos, porque os endereços mudam.
- Ao sair pela opção 0, o programa grava o tamanho e o CRC32 do `steam.bin` em `indices.meta`.
  Na próxima execução, se o arquivo de dados não bater com isso (foi alterado fora do programa
  ou o programa foi fechado no meio), os índices são reconstruídos automaticamente.
- A opção 14 confere que a Árvore B+, o Hash e as duas listas invertidas batem exatamente com os
  registros válidos do arquivo de dados.

### Testes da Etapa 2

```bash
java -cp out tests.Etapa2Tests          # roda a partir da pasta raiz do projeto
```

- Árvore B+ de ordens 3, 4, 5, 8 e 64 contra um `TreeMap`, com 20 mil operações aleatórias
  (inserir, remover, buscar, trocar endereço) e conferência das regras da árvore (mínimo e máximo
  de chaves, folhas na mesma profundidade, encadeamento das folhas, separadores).
- Hashing Estendido com cestos de 1, 3, 50 e 542 pares contra um `HashMap`, conferindo
  `h(k) = k mod 2^p` e a consistência do diretório.
- Lista invertida contra um mapa termo → conjunto de ids.
- CRUD indexado com 3.000 operações aleatórias sobre uma **cópia** do `steam.bin`, conferindo a
  coerência dos quatro índices com o arquivo de dados e as pesquisas combinadas.

Resultado: 285.909 verificações, 0 falhas. Tempo médio de uma leitura por id nessa execução:
varredura sequencial ≈ 46 ms, Árvore B+ ≈ 0,004 ms, Hash ≈ 0,005 ms.

## Etapa 1 — Arquivo sequencial e ordenação externa

### Entidade e tipos de campo exigidos

A entidade `Game` (model/Game.java) representa um jogo, cobrindo os 5 tipos
de campo pedidos no enunciado:

| Requisito                        | Campo             | Observação |
|-----------------------------------|--------------------|------------|
| String de tamanho fixo            | `developer`        | 30 bytes fixos (trunca/preenche com espaço) |
| String de tamanho variável        | `name`             | `DataOutputStream.writeUTF` |
| Data                              | `releaseDate`      | gravada como `epochDay` (long) |
| Lista de valores com separador    | `genres`           | separador `;` (mesmo separador já usado no CSV original) |
| Inteiro / Float                   | `price` (float), `positiveRatings`/`negativeRatings` (int) | |

O `appid` da Steam é usado como **id** (chave primária) do registro.

### Estrutura do arquivo binário (GameFile)

```
[Cabeçalho] int  -> último id utilizado (4 bytes)
[Registro]  byte lápide (' ' válido / '*' removido) | int tamanho | byte[tamanho] vetor de bytes do objeto
[Registro]  ...
```

`model/Game.java` cuida apenas da (de)serialização do objeto em si
(`toByteArray`/`fromByteArray`). `file/GameFile.java` é quem envolve esse
vetor de bytes com a lápide e o indicador de tamanho, e implementa o CRUD:

- **create**: grava no fim do arquivo, atualizando o cabeçalho quando um id
  novo (maior que o último usado) é inserido.
- **read(id)**: varredura sequencial; para registros inválidos (removidos)
  ou com id diferente, pula direto `tamanho` bytes sem desserializar o
  objeto inteiro (otimização simples).
- **update**: se o novo registro serializado tem o mesmo tamanho do antigo,
  sobrescreve no próprio local; se o tamanho mudou, marca o antigo como
  removido (lápide) e grava o novo no fim do arquivo — exatamente como pede
  o enunciado.
- **delete(id)**: apenas marca a lápide do registro como removido.

### Ordenação Externa (`sort/ExternalSort.java`)

Implementa **Intercalação Balanceada de Múltiplos Caminhos** (Balanced
Multiway External Merge Sort), recebendo como parâmetros:

- **número de caminhos** — quantidade de arquivos temporários usados tanto
  na distribuição quanto na intercalação;
- **número máximo de registros em memória primária** — tamanho de cada bloco
  ordenado em memória (run inicial).

**Fase 1 — Distribuição:** lê apenas os registros *válidos* do arquivo de
origem em blocos de até N registros, ordena cada bloco em memória (por id)
e grava os blocos ordenados alternadamente nos arquivos-caminho.

**Fase 2 — Intercalação:** a cada rodada, agrupa uma run de cada um dos
arquivos-caminho e faz a intercalação (k-way merge, com fila de prioridade)
delas em uma única run maior, distribuindo o resultado nos arquivos da
próxima geração. Repete até restar uma única run.

Como só os registros válidos entram na ordenação, o arquivo resultante já
sai **compactado** (sem lápides nem espaços de registros antigos) — como
pedido no enunciado.

Ao final, o menu pergunta se o usuário deseja substituir o arquivo binário
principal pelo arquivo ordenado, para que as operações de CRUD seguintes
passem a atuar sobre ele.

## Etapa 3 — Compactação e Casamento de Padrões

Opções adicionadas ao menu principal:

| Opção | O que faz |
|-------|-----------|
| 9  | Compacta a base (`data/steam.bin`) com **Huffman** e **LZW**, mostra ganho/perda e tempo de cada um e diz qual foi melhor |
| 10 | Descompacta uma versão **X** e **substitui** o arquivo de dados pelo resultado, mostrando o tempo de cada algoritmo |
| 11 | Busca um padrão (nome, desenvolvedora, gêneros ou arquivo inteiro) com **KMP** e **Boyer-Moore** e compara os dois |

### Compactação (`compress/`)

Os algoritmos recebem o arquivo binário **inteiro** como vetor de bytes, sem conhecer a
entidade `Game`. Por isso são compactados todos os campos, incluindo o cabeçalho (último id),
as lápides, os indicadores de tamanho e as strings, e a descompressão devolve o arquivo
byte a byte idêntico ao original.

- **Nome dos arquivos gerados:** `nomeArquivo` + `NomeAlgoritmo` + `Compressao` + `X`, por exemplo
  `steamHuffmanCompressao1.bin` e `steamLZWCompressao1.bin`. Cada execução da opção 9 cria uma
  nova versão (X = 1, 2, 3, ...) para os dois algoritmos, sem apagar as anteriores.
- **Huffman** (`Huffman.java`): frequência de cada um dos 256 valores de byte, árvore de Huffman
  e código de bits por byte. O arquivo compactado guarda a tabela de frequências e o
  descompressor reconstrói a mesma árvore (os empates são desfeitos de forma determinística).
- **LZW** (`LZW.java`): **dicionário inicial definido pelo grupo** com os 256 valores de byte
  (códigos 0–255) mais o código de controle `CLEAR` (256); as sequências aprendidas começam no
  código 257. Os códigos têm largura variável (9 a 16 bits) e, quando o dicionário enche, o
  compressor emite `CLEAR` e recomeça do dicionário inicial.
- **Descompressão:** o usuário informa a versão X; os dois algoritmos são executados e
  cronometrados, o resultado dos dois precisa ser idêntico e o arquivo de dados é substituído
  (gravando primeiro em um arquivo temporário).
- **Medidas:** o ganho é `(1 - tamanho compactado / tamanho original) * 100` (valor negativo
  indica perda). O tempo considera só a execução do algoritmo sobre os bytes em memória, sem a
  leitura/gravação dos arquivos. Antes de gravar, a compressão é conferida descompactando
  em memória.

Exemplo de resultado com o `steam.bin` deste repositório (8.355.097 bytes):

| Algoritmo | Tamanho compactado | Ganho |
|-----------|-------------------:|------:|
| Huffman   | 5.391.529 bytes    | 35,47% |
| LZW       | 2.996.657 bytes    | 64,13% |

O LZW comprime mais porque os registros têm muitas **sequências** repetidas (nomes de gêneros,
desenvolvedoras, a mesma estrutura de campos em todo registro), e o dicionário aproveita isso. O
Huffman só enxerga a frequência de bytes isolados. Em compensação o Huffman costuma comprimir
mais rápido, e o LZW descomprime mais rápido (a descompressão do Huffman lê um bit por vez).

### Casamento de padrões (`search/`)

Foram escolhidos **KMP** e **Boyer-Moore** (a força bruta não é permitida). A busca pode ser
feita no nome, na desenvolvedora, nos gêneros ou no arquivo binário inteiro (bytes). O padrão e o
texto são comparados como bytes UTF-8, o que encontra as mesmas ocorrências que a comparação
por caracteres, inclusive com acentos. Nos campos de texto é possível ignorar maiúsculas e
minúsculas.

**Justificativa da escolha:**

- **KMP** nunca volta no texto e tem custo garantido de O(n + m) no pior caso, qualquer que seja
  o padrão. É a escolha segura para padrões com muita repetição (por exemplo `aaaa`) e para
  varrer o arquivo de forma estritamente sequencial.
- **Boyer-Moore** compara o padrão da direita para a esquerda e usa as heurísticas do caractere
  ruim e do sufixo bom para pular vários bytes de uma vez. Com um alfabeto grande (texto em
  inglês, 256 valores de byte) e padrões de tamanho médio, costuma examinar bem menos de n bytes.
- Escolher um de cada tipo permite **comparar na prática** um algoritmo de custo previsível com
  um de bom desempenho médio. A opção 11 mostra, para cada um, ocorrências, número de
  comparações e tempo. Por exemplo, ao buscar `counter` no nome dos jogos, o KMP fez 1.535.100
  comparações e o Boyer-Moore 236.616, com o mesmo número de ocorrências (90).
- O tempo é medido sobre textos já carregados em memória e depois de uma passada de
  aquecimento da JVM, para a comparação ser justa. Como a base é pequena, o tempo dos dois
  fica próximo; a diferença aparece melhor na contagem de comparações.

### Testes

```bash
javac -d out $(find src -name "*.java")
java -cp out tests.Etapa3Tests          # roda a partir da pasta raiz do projeto
```

Os testes conferem a ida e volta (compactar e descompactar) de Huffman e LZW em casos de borda
(arquivo vazio, 1 byte, um só símbolo, dados aleatórios que fazem o dicionário do LZW encher e
reiniciar) e no arquivo real, a recusa de arquivos inválidos ou truncados, e KMP e Boyer-Moore
contra um oráculo simples em mais de 2000 combinações de texto e padrão.

## Autoria

Todo o código (parsing do CSV, serialização binária, CRUD sequencial,
ordenação externa, Árvore B+, Hashing Estendido, listas invertidas,
compactação Huffman e LZW, e casamento de padrões KMP e Boyer-Moore) é autoral, com exceção das classes de E/S de arquivo do
próprio Java (`RandomAccessFile`, `DataInputStream`/`DataOutputStream`),
conforme permitido no enunciado.
