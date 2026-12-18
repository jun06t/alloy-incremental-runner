# alloy-incremental-runner

[English](README.md) | 日本語

Alloy の多数の `run`/`check` 命令を、命令ごとに CNF へ変換せず、**1回の CNF 変換**で
実行する実験です。

> **状態：PoC（概念実証）** `bin/alloy-test` で `.als` のテストを実行できます。ただし Alloy 6.2.0 の
> 内部実装に依存しており、このリポジトリのモデルでしか確認していません。

## 背景

Alloy は、モデル・facts・scope が同じ命令でも、`run`/`check` のたびに
Kodkod/Pardinus で SAT 問題（CNF）への変換をやり直します。命令の多いテストスイートでは、
この変換が命令の数だけくり返されます。

このリポジトリでは、同じ条件の命令群で変換を1回にまとめても、
**標準の Alloy と完全に同じ SAT/UNSAT 判定**が得られるかを確認します。
目的は変換の再利用で、SAT Solver 自体の高速化ではありません。

## 仕組み

```txt
facts && (sel_1 => goal_1) && (sel_2 => goal_2) && ... && (sel_n => goal_n)
                         │
                         │  1回だけ CNF に変換（Kodkod/Pardinus）
                         ▼
                1つの SAT4J Solver に1つの CNF
                         │
   命令 i：assumptions  sel_i = 真、sel_j = 偽（j ≠ i）で求解する
```

1. Kodkod の bounds とオプション（scope、bitwidth、対称性除去の設定など）が
   完全に一致する命令を1つのグループにまとめます。
2. 各命令の goal を取り出します。`run` では述語の本体、`check` では assertion の否定です。
   goal は、SAT 変数を1つだけ持つ selector relation でガードします。
   ガードする前に、静的な goal は命令ごとに skolem 化され、skolem 関係は命令間で共有されます。
   これをしないと、Kodkod はガードの内側の存在量化を skolem 化しないため、求解が最大350倍
   遅くなりました（[docs/results.md](docs/results.md) の Step 5）。
3. ガードした問題を1回だけ変換し、各 selector の変数番号を Kodkod の `Translation`
   から取得します。変数番号を推測することはありません。
4. 同じ CNF に対し、その命令の selector だけを真にする assumptions を渡して求解します
   （SAT4J のインクリメンタル求解）。
5. SAT の場合は、取り出した解が facts とその命令の goal を満たすかを確認します。
   `bin/alloy-test` は、得られた判定を `expect` と比べます。標準の Alloy は
   実行し直しません。標準の Alloy との比較は、比較用のテスト（`EngineComparisonTest`、
   `scripts/test.sh`）で、全命令について行います。

時間モデルは、Pardinus と同じく trace の長さごとに1回ずつ変換され、その長さの CNF で
未判定の命令をすべて求解します。

次の命令は標準の Alloy で実行され、結果に `fallback` と表示されます。

- 未対応の命令（親を持つ greedy な命令など）
- 共有した CNF の作成や求解に失敗した命令（メモリ不足を含む）
- 共有した CNF で得た答えを、モデルに照らして確かめられなかった命令（ほかの命令は共有した CNF のまま）

CNF を共有すると変換の回数は減りますが、各命令の式をセレクター越しに解くため、標準の Alloy より
求解が大きく遅くなる命令があります。そこで、共有しても時間が減らない命令は、次の3つのルールで
標準の Alloy で実行され、結果に `standard` と表示されます。

1. グループに命令が1つしかない場合。共有できる変換がありません。
2. 各グループの最初の命令は標準の Alloy で解かれ、その時間が測られます。この時間が
   `--min-shared-ms`（既定は 100 ms）より短ければ、グループ全体が標準の Alloy で実行されます。
   変換が軽いので、共有しても時間がほとんど減らないためです。
3. 共有した CNF での求解時間の合計が、その最初の命令にかかった時間を超えた命令は、標準の Alloy で
   解き直されます（`--no-solve-limit` で止められます）。損になる時間は、標準の Alloy で1命令を
   解く時間程度までです。

ルールが変えるのは、どちらのエンジンで解くかだけで、答えは変わりません。
`--min-shared-ms 0 --no-solve-limit` を付けると、命令が2つ以上のグループはすべて CNF を共有します。

`check { all rs: set Room | ... }` のように、集合を範囲にとる変数を宣言する命令も、標準の Alloy で
実行され、`standard` と表示されます。標準の Alloy は、否定した assert（`some rs: set Room`）を
式の最上位で skolem 化します。共有した CNF では式がセレクターの下にあり、時間の式は skolem 化されない
ため、Kodkod が変換できません。グループのほかの命令は、そのまま CNF を共有します。

実行が省略される命令はなく、エラーが UNSAT として扱われることもありません。

## 進捗

| Step | 内容 | 状態 |
| --- | --- | --- |
| 0 | 環境構築：Alloy 6.2.0 の jar、ハッシュの固定 | 完了 |
| 1 | SAT4J：1つの Solver で assumptions を変え SAT → UNSAT → SAT | 合格 |
| 2 | Kodkod：1回の変換で、複数のテストを selector で判定 | 合格 |
| 3 | Alloy の静的モデルを end-to-end で実行 | 合格 |
| 4 | Alloy 6 の時間モデル（Pardinus） | 合格 |
| 5 | 生成した公開モデルでのベンチマーク | 合格（正しさ）。変換の比重が大きいモデルで速くなる |
| 6 | Go/No-Go の判断、CLI、CI | 条件付き Go：全件正しい。変換の比重が大きいモデルで速くなる |

ここまでの結果：

- Step 2：5シナリオ・21テストで、標準の Kodkod と判定が一致しました。変換回数は21回から5回に減りました。
- Step 3：3つの Alloy ファイル・30命令（SAT 18 / UNSAT 12）で、標準の Alloy と `expect` の値に
  一致しました。変換回数は30回から13回に減りました。
- Step 4：2つの Alloy ファイル・23の時間モデルの命令で、標準の Alloy、`expect` の値、SAT の解の
  trace の長さに一致しました。変換回数は60回から26回に減りました。Pardinus は trace の長さごとに
  変換するため、再利用も長さごとになります。
- selector と変数の対応を意図的にずらすと、比較が失敗します（終了コード 1）。
- Step 5：生成した15モデル・555命令で、標準の Alloy と `expect` の値に一致しました。100命令での
  変換と求解の時間（中央値）は、共有する fact が重いモデルで3.3倍速く（242 → 73 ms）、時間モデルで
  2.5倍速く（377 → 151 ms）なりました。変換がもともと軽いモデルでは0.85〜1.3倍でした。共有した
  CNF の求解が遅くなり、変換を減らした分が相殺されるためです。
- Step 6：命令の順序を入れ替えたり、同じ命令をくり返したりしても、判定は変わりませんでした
  （1578命令）。`alloy-test` CLI と、標準の Alloy と比べるテストを CI で実行します。判断は条件付きの
  Go です。判定はすべて正しく、変換に時間がかかるモデルでだけ速くなります。

各 Step の実行コマンド、方法、分かったことは [docs/results.md](docs/results.md)（英語）にあります。

## リリースの jar を使う

GitHub Release には `alloy-test-X.Y.Z.jar` と、その SHA-256 があります。Alloy の jar は
含まれていません。[Alloy 6.2.0](https://github.com/AlloyTools/org.alloytools.alloy/releases/tag/v6.2.0)
（`org.alloytools.alloy.dist.jar`）をダウンロードし、同じフォルダに置いてください。Java 17 以上が必要です。

```bash
java -jar alloy-test-X.Y.Z.jar run path/to/models/
java -jar alloy-test-X.Y.Z.jar --version      # 見つかった Alloy のバージョンも表示する
```

`alloy-test` は Alloy の内部実装を読むため、6.2.0 以外の Alloy では実行を止めます（終了コード 2）。
内部実装はバージョンごとに異なるためです。

## ソースから使う

必要なもの：JDK 17 以上、`curl`、`shasum` または `sha256sum`。ビルドには Gradle の wrapper
（`./gradlew`）を使います。Gradle は初回の実行時にダウンロードされます。

```bash
scripts/setup.sh    # Alloy 6.2.0 の jar を .alloy/ にダウンロードし、SHA-256 を照合する

bin/alloy-test run fixtures/                       # CNF を共有して実行する（既定）
bin/alloy-test run fixtures/ --min-shared-ms 0     # 小さな fixture でも CNF を共有する（下記を参照）
bin/alloy-test run fixtures/ --engine baseline     # 標準の Alloy で、命令ごとに変換する
bin/alloy-test run fixtures/ --json report.json    # 機械可読なレポートも書き出す
```

`bin/alloy-test` は、初回と、ソースが jar より新しいときに、Gradle（`scripts/build-jar.sh`）で
`dist/alloy-test-<VERSION>.jar` を作ります。

### 出力

`alloy-test run` は、ユニットテストのランナーと同じように、ファイルごとに1行を出力し、
確認が必要な命令だけ詳しく表示します。

```txt
fixtures/static/graph.als .............. ok (14)
fixtures/runner/library.als F.xX.F FAIL (6)

FAIL  fixtures/runner/library.als:25  Check EveryBookHasLoan for 3 expect 0
      expected UNSAT, got SAT
      counterexample: out/fixtures/runner/library/EveryBookHasLoan-solution-0.md
XFAIL fixtures/runner/library.als:27  Run LoanExists for 3 expect 0
      expected UNSAT, got SAT  [known failure: expect is wrong on purpose (XFAIL)]
      instance: out/fixtures/runner/library/LoanExists-solution-0.md
XPASS fixtures/runner/library.als:28  Run NoLoanAtAll for 3 expect 1
      matched expect (SAT) but is in --known-failures (...); remove it from the list
...

20 commands in 2 files: 16 passed, 2 failed, 1 xfail, 1 xpass, 0 errors
(0.25s, engine incremental, 20 translations, 0 shared CNFs, 20 standard, 0 fallback, 0.02s writing solutions)
```

| 記号 | 結果 | 意味 |
| --- | --- | --- |
| `.` | `PASS` | 答えが `expect` と一致した |
| `F` | `FAIL` | 答えが `expect` と違った |
| `x` | `XFAIL` | `expect` と違ったが、`--known-failures` に載っている |
| `X` | `XPASS` | `expect` と一致したが、`--known-failures` に載っている（一覧が古い） |
| `E` | `ERROR` | 答えが得られなかった（構文エラー、Solver のエラーなど）。UNSAT としては扱わない |
| `?` | `NOEXPECT` | 命令に `expect` がない |

`FAIL`、`XPASS`、`ERROR` が1件でもあれば終了コードは 1、使い方の誤りは 2、それ以外は 0 です。
`--verbose` を付けると、全命令の表が使ったエンジン（`incremental`、`standard`、`fallback`、`baseline`）付きで
表示されます。`--json FILE` を付けると、すべての結果が JSON で書き出されます。色は端末に出力するときだけ
付き、`NO_COLOR` が設定されているときと `--no-color` を付けたときは付きません。ファイル名、メッセージ、
既知の失敗の理由に含まれる制御文字は、`\uXXXX` と表示されます。

`--timeout SECONDS` を付けると、実行全体がその秒数を超えたときに終了コード 1 で終わります。付けなければ
時間の制限はありません。プロセスはその場で終了するため、集計と `--json` のファイルは書かれません。

### 既知の失敗

`--known-failures FILE`（複数指定可）には、`expect` と一致しないことが分かっている命令を、
1行に1つ `<ファイル> <命令のラベル> [理由]` の形式で書きます。`#` 以降はコメントです。ファイルの
パスは現在のディレクトリからの相対パスで書きます。一覧に載った命令が失敗すると `XFAIL` になり、
実行全体は失敗しません。一覧に載った命令が成功すると `XPASS`、ファイルにないラベルが載っていると
`ERROR` になります。そのため、一覧が古くなると気づけます。`ERROR` は `XFAIL` にはなりません。

### `alloy exec` のオプション

`alloy-test run` は、`alloy exec`（Alloy 6.2.0）のオプションを同じ名前で受け付けます。

| オプション | 意味 |
| --- | --- |
| `-o`, `--output DIR` | `receipt.json` と解ファイルを書き出す（後述） |
| `-t`, `--type T` | 解ファイルの形式：`none`、`text`、`table`（既定）、`json`、`xml` |
| `-c`, `--command C` | この番号の命令、またはこの glob に一致するラベルの命令だけを実行する |
| `-r`, `--repeat N` | 解ファイルに書く命令ごとの解の数（`0` はすべて。既定は 1） |
| `-s`, `--solver S` | SAT Solver（既定は `sat4j`）。共有した CNF には SAT4J が必要なため、他の Solver では全命令を標準の Alloy で実行する |
| `-y`, `--ymmetry N` | 対称性除去（既定は 20） |
| `-d`, `--depth N` | skolem の深さ（既定は 0） |
| `-u`, `--unrolls N` | 再帰の展開回数（既定は -1） |
| `-n`, `--nooverflow` | 算術オーバーフローを含むモデルを除く |
| `-q`, `--quiet` | ファイルごとの行を出力しない |
| `-f`, `--force` | 受け付けるだけ。前回の実行で書いたファイルは常に置き換える |

`alloy exec` 6.2.0 との違い：

- `-e`（evaluator）は対話的な機能のため対応していません。
- `alloy exec` 6.2.0 では `-y` が効かず、`-d` が skolem の深さと対称性の両方を設定します。
  `alloy-test` では、`-y` は対称性だけ、`-d` は skolem の深さだけを設定します。

ランナーのオプション：`--engine incremental|baseline`、`--batch-size N`、`--min-shared-ms MS`、
`--no-solve-limit`、`--known-failures FILE`、`--solutions failed|all|none`、`--json FILE`、
`--timeout SECONDS`、`--verbose`、`--no-color`、`--no-check-models`。

### 出力ディレクトリ

`--output DIR` を付けると、`alloy exec --output` と同じ形式で `receipt.json` と
`<命令のラベル>-solution-<n>.<txt|md|json|xml>` が書かれます。PATH に `.als` ファイルを1つだけ
指定したときは、`alloy exec` と同じく `DIR` に直接書かれます。それ以外は、ファイルごとに
`DIR/<.als を除いたパス>/` に書かれます。書く前に、そのディレクトリから前回の `receipt.json` と
`*-solution-*` のファイルが削除されます。他のファイルは残ります。
ファイルごとのディレクトリは、必ず `DIR` の下に作られます。次のときはそのファイルが ERROR になり、
何も削除されず、何も書かれません。`.als` を除いたファイル名が空、`.`、`..` のとき。別のファイルが
同じディレクトリを使っているとき（カレントディレクトリの外のファイルは、ファイル名だけで
ディレクトリが決まります）。途中のディレクトリがシンボリックリンクのとき。
修飾されたラベル（`L/p`）の `/` は、ファイル名では `.` になります（`L.p-solution-0.md`）。
標準の Alloy で答えた命令（エンジンが `standard` か `fallback`）は、その答えから解ファイルを書きます。
共有した CNF からは Alloy のインスタンスが得られないため、共有した CNF で答えた命令は、標準の Alloy で
解き直して解ファイルを書きます。書く命令1つにつき、変換が1回増えます。`--solutions` で、解ファイルを書く命令を選びます。

| `--solutions` | 解ファイルを書く命令 |
| --- | --- |
| `failed`（既定） | SAT で、`FAIL`、`XFAIL`、`XPASS` の命令（`check` なら反例） |
| `all` | SAT のすべての命令（`alloy exec` と同じ） |
| `none` | なし（`receipt.json` だけ） |

`receipt.json` には `alloy exec` と同じ項目（オプション、sig、命令と `solution` の一覧）が入ります。
各命令には、さらに `alloyTest` の項目として `satisfiable`（`true`/`false`/`null`）、`result`
（`PASS`、`FAIL` など）、`engine`、`solutionFiles` が入ります。解ファイルは一部の命令にしか書かれないため、
SAT か UNSAT かは解ファイルの有無ではなく `alloyTest.satisfiable` で判定してください。

`--solutions all` のとき、解ファイルと `receipt.json` は、同じファイルとオプションで実行した
`alloy exec` の出力と、実行時間と `alloyTest` の項目を除いて一致します。`scripts/test.sh` が
`scripts/compare_exec_output.py` を使い、`-t` のすべての形式で確認します。

PoC の各 Step とテストは次のコマンドで実行できます。

```bash
scripts/test.sh     # テストをすべて実行する（CI でも実行）。./gradlew test と、以下の確認
./gradlew test      # JUnit だけを実行する：全 fixture での両エンジンの比較と、CLI のテスト
./gradlew jar       # dist/alloy-test-<VERSION>.jar を作る
./gradlew -Plint lint   # 静的解析：Error Prone（JDK 21 以上）付きの javac -Werror と PMD（CI でも実行）

scripts/run-class.sh SatSmoke                            # Step 1
scripts/run-class.sh KodkodSmoke                         # Step 2
scripts/run-class.sh CompareEngines fixtures/static/*.als     # Step 3
scripts/run-class.sh CompareEngines fixtures/temporal/*.als   # Step 4
benchmarks/run.sh                                        # Step 5（他の Java のプロセスがないときに実行する）
```

実行すると命令ごとの結果が表で表示され、判定が1件でも違えば終了コード 1 で終わります。
`KodkodSmoke` と `CompareEngines` に `--corrupt-mapping` を付けると、必ず失敗するはずの
確認用の実行になります。

`scripts/run-class.sh` は、Gradle でコンパイルし、指定した main クラス（パッケージ
`io.github.jun06t.alloytest`）を `scripts/java.sh` 経由で実行します。`scripts/java.sh` は次の環境変数を読みます。

| 変数 | 意味 |
| --- | --- |
| `JAVA_XMX` | 最大ヒープ（既定値 `2g`） |
| `LOWPRIO=1` | CPU 優先度を最低にして実行します（`nice`、macOS では `taskpolicy -b` も使用）。同じマシンの他の作業に影響を与えないためのものです。計測値が変わるので、ベンチマークでは使いません。 |
| `DEBUG_GROUPS=1` | `CompareEngines` が命令のグループ分けを表示します |
| `DEBUG_SOLVE=1` | `CompareEngines` が、共有した CNF での命令ごとの求解時間を表示します |
| `PRE_SKOLEMIZE=0` | 命令ごとの skolem 化を止めます（比較用。大幅に遅くなります） |

## 構成

```txt
src/main/java/io/github/jun06t/alloytest/   CLI とエンジン（リリースの jar に入る）
  CapturingSolver.java    SAT4J 上の Kodkod SATSolver。solve(assumptions) を追加
  CapturingFactory.java   Kodkod に渡す SATFactory。変換回数を数える
  AlloyFrame.java         Alloy が命令ごとに作る Kodkod の問題を取り出す
  CountingSat4jFactory.java  Alloy 既定の SAT4J Solver。変換回数を数える（比較用）
  AlloyBatch.java         Step 3-4：2つのエンジン（共有した CNF と標準の Alloy）と比較用の compare()
  SkolemSlots.java        guard の前に命令ごとに skolem 化する。skolem 関係は命令間で共有する
  AlloyTest.java          Step 6：alloy-test CLI（ファイルを実行する）
  CliOptions.java         alloy-test のオプションを record に読み込む
  TestReport.java         alloy-test の出力（進捗の行、詳細、集計、JSON）
  KnownFailures.java      --known-failures の一覧を読む
  SolutionFiles.java      alloy exec と同じ形式の解ファイルと receipt.json を書く
experiments/java/io/github/jun06t/alloytest/  PoC の検証用（jar には入らない）
  SatSmoke.java           Step 1
  KodkodSmoke.java        Step 2
  CompareEngines.java     Step 3-4：両エンジンの答えを命令ごとに表で比べる（ベンチマーク、order_check 用）
  Bench.java              Step 5：1ファイルを1つの方式で計測する（JSON 1行）
src/test/java/io/github/jun06t/alloytest/   JUnit のテスト
  EngineComparisonTest.java  全 fixture とベンチマークのモデルでの両エンジンの比較、fallback、確認用の失敗
  AlloyTestCliTest.java   CLI：終了コード、出力、--json、--known-failures、--output
build.gradle.kts          Gradle のビルド：jar、test、lint（Error Prone、PMD）。gradlew は wrapper
scripts/                  setup.sh（Alloy の jar の取得とハッシュ照合）、java.sh（java の実行用）、
                          run-class.sh（main クラスを1つ実行する）
bin/alloy-test            CLI の実行用スクリプト（ソースが変わったときに jar を作り直す）
scripts/build-jar.sh      dist/alloy-test-<VERSION>.jar と SHA-256 を作る
VERSION                   リリースのバージョン。タグ vX.Y.Z と一致させる
.github/workflows/        test.yml（push と PR でテスト）、release.yml（タグでリリース）
scripts/test.sh           すべてのテスト（JUnit、smoke テスト、alloy exec との出力比較、リリースの jar）。CI で実行する
config/pmd-ruleset.xml    PMD のルール。除外したルールには理由を書いている
benchmarks/               gen.py（モデル生成）、models/、sanity/、run.sh、report.py、order_check.py
fixtures/static/          expect 付きの静的な Alloy モデル
fixtures/temporal/        expect 付きの時間モデル（Alloy 6）
fixtures/errors/          構文エラーを含むファイル（CLI のテスト用）
fixtures/runner/          わざと誤った expect を含むモデルと、既知の失敗の一覧（CLI のテスト用）
docs/results.md           各 Step の結果と分かったこと
```

## リリースの手順

1. `VERSION` にバージョンを書き、`main` にマージします。
2. 同じバージョンのタグを push します：`git tag v0.1.0 && git push origin v0.1.0`
3. `release.yml` が、タグと `VERSION` が一致するかを確認します。そのうえで `scripts/test.sh` を
   実行し、jar を作って、jar と SHA-256 を付けた GitHub Release を公開します。
   テストとビルドは、リポジトリを読む権限だけのジョブで実行されます。jar を公開するのは別のジョブで、
   このジョブはリポジトリと依存ライブラリのコードを実行しません。
   タグが、実行を始めた push のコミットを指さなくなっていたら、ビルドは止まります。
4. リリースのジョブは、jar をどこでビルドしたかの記録（build provenance attestation）も残します。
   ダウンロードした jar は、次のコマンドで確認できます。
   `gh attestation verify alloy-test-X.Y.Z.jar --repo jun06t/alloy-incremental-runner`

ワークフローが使う Action は、`.github/workflows/actions.lock` でコミットに固定しています。
`uses:` の行を変えたら、`gh actions-lock`（[gh-actions-lock](https://github.com/github/gh-actions-lock)
拡張）を実行して、ロックファイルをコミットします。

Gradle は、ダウンロードするプラグインとライブラリの SHA-256 を `gradle/verification-metadata.xml` と
照合します。CI は、`gradle-wrapper.jar` を Gradle が公開しているチェックサムと照合します。
プラグインや依存のバージョンを変えたら、空の Gradle キャッシュでこのファイルを書き直し、差分を確認します。
キャッシュにファイルが残っていると、そのファイルは書き出されません。

```bash
GRADLE_USER_HOME="$(mktemp -d)" ./gradlew --write-verification-metadata sha256 \
  -Plint lint test jar experimentsClasses
```

`scripts/setup.sh` は、SHA-256 が一致した Alloy の jar だけを `.alloy/` に置きます。すでに `.alloy/` にある
jar が一致しないときは、その jar を `*.rejected` に移動します。

## 他人が書いたモデルを実行するとき

`alloy-test` は、実行した人の権限で動きます。サンドボックスではありません。他人が書いたモデルを
実行するときは、次の点に注意してください。

- `open` は、指定した PATH の外にある `.als` と `.md` も読みます。Alloy は、ファイルの `module` 宣言から
  決まるディレクトリを起点に探すため、親ディレクトリも対象になります。ファイルへのシンボリックリンクも
  たどります。`receipt.json` には、各 `.als` ファイルのソースが入ります。
- モデルは大きなスコープを指定できます。`--repeat 0` はすべての解を書き出します。時間は `--timeout` で、
  メモリは `bin/alloy-test` の `JAVA_XMX`（既定は `2g`）で制限できます。
- 読まれて困るファイルがないコンテナや CI のジョブで実行してください。

## 制限事項

- **Alloy 6.2.0 のみ対応しています。** Alloy には、命令の Kodkod の式と bounds を返す公開 API がありません。
  そのため `AlloyFrame` が、Alloy の非公開メンバー6個をリフレクションで読みます。
  jar は改変していません。他のバージョンの Alloy では修正が必要になる可能性があります。
- **解（インスタンスと trace）** は Kodkod のレベルで確認しています。共有した CNF で答えた命令の
  解ファイルは、標準の Alloy で命令を解き直して書きます（「出力ディレクトリ」を参照）。
- Alloy は `expect 1` の命令で対称性除去を切ります。そのため、`expect 1` の命令は別グループになり、
  再利用できる範囲が狭くなります。
- **速くなるかはモデルによります。** 変換が実行時間の多くを占めるモデルで速くなります。標準の Alloy が
  1命令を数 ms で解くモデルでは、ルール 2 でグループが標準の Alloy で実行されるので、標準の Alloy と
  同じくらいの時間になります。ルール 3 は実時間で判定するので、マシンの負荷によって、命令を解くエンジンが
  変わることがあります。答えは変わりません。速さを前提にする前に、両方のエンジンで計測してください。
- グループはバウンドとオプションが同じ命令でまとめるので、`steps` やスコープが違う命令は CNF を
  共有しません。時間モデルの命令は、まだ命令ごとに skolem 化していません。

## 参考資料

- Alloy 6.2.0：<https://github.com/AlloyTools/org.alloytools.alloy/tree/v6.2.0>
- SAT4J：<https://www.sat4j.org/>
- COMBA, Automated Combinatorial Test Generation for Alloy (ASE 2025)：
  <https://nmaguirre.github.io/assets/pdf/ase2025b.pdf>。assumptions 付きの SAT 求解でテストを生成しています。

## ライセンス

MIT です。[LICENSE](LICENSE) を参照してください。Alloy の配布 jar はセットアップ時に
ダウンロードし、このリポジトリでは再配布しません。jar には Kodkod/Pardinus（MIT）と
SAT4J（jar 内の `LICENSES/SAT4J.txt` によると LGPL 2.1）が含まれます。詳しくは jar の
`LICENSES/` ディレクトリを参照してください。
