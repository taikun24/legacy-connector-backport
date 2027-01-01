# Legacy Connector Backport

[Legacy Connector](https://github.com/KyleBeep/Legacy-Connector) (NeoForge 1.21.1) を Forge 1.20.1 向けに変換した非公式ビルドです。1.6.4、1.7.10、1.12.2 の Forge Mod を、改造せずに Minecraft 1.20.1 で読み込みます。

This is an unofficial Forge 1.20.1 build of KyleBeep's [Legacy Connector](https://github.com/KyleBeep/Legacy-Connector), converted from its NeoForge 1.21.1 source. It loads unmodified Forge mods of 1.6.4, 1.7.10 and 1.12.2. Please report problems here, not to KyleBeep.

アルファ版です。使う前にワールドのバックアップを取ってください。

## 導入

1. Minecraft 1.20.1 に Forge 47.2.0 以降と Java 17 を用意します。
2. [Releases](https://github.com/taikun24/legacy-connector-backport/releases) から `legacyconnector-forge-<バージョン>.jar` を取得し、`mods/` に入れます。
3. 旧バージョンの Mod を `mods/1.6.4/`、`mods/1.7.10/`、`mods/1.12.2/` のうち、対応するフォルダーに入れます。

[Legacy Connector For Forge](https://github.com/kaitu710-7878/legacy-connector-for-forge) とは Mod ID が同じなので、同時には使えません。

不具合は本家ではなく、このリポジトリの [Issues](https://github.com/taikun24/legacy-connector-backport/issues) に報告してください。

## 対応状況

元にしているのは本家の v0.6.3 です。本家にある 1.13 以降、Fabric、Beta 1.7.3 の Mod への対応は含まれていません。

| 確認 | 環境 | 結果 |
|---|---|---|
| 本家のテスト用 Mod の自己テスト | 専用サーバー (Forge 47.4.10) | すべて成功 |
| 本家のクライアントの自己テスト | クライアント (Forge 47.2.0) | 問題 0 件 |
| GT New Horizons 2.9.3 の Mod を入れて起動 | クライアント (Forge 47.2.0) | ワールドに入れる。読み込みに失敗する Mod は無い (JourneyMap は外した) |

遊び続けたときの動作、マルチプレイ、機械の動作は確認していません。

分かっている問題は次のとおりです。

- GT New Horizons を以前の版 (v0.6.2-forge1.20.1-alpha.1) で起動したことがあると、`config/ExtraUtilities.cfg` が書き換わっていて dreamcraft の読み込みに失敗します。このファイルを配布時のものに戻してください。
- GT New Horizons では、一部のブロックのテクスチャや Mod の画面の一部が正しく動かないことがあります。
- JourneyMap 1.7.10 を入れると、読み込み画面から進みません。
- 起動の途中で、クラッシュログを残さずに終了したことが 1 回あります (0xC0000005)。原因は分かっていません。

本家 v0.6.3 に無い修正も入っています。一覧は [port/FIXES.md](port/FIXES.md) にあります。

## 構成

| 場所 | 中身 |
|---|---|
| `upstream/` | 本家の submodule。v0.6.3 に固定。編集しない |
| `converter/` | 変換器。本家のソースを 1.21.1 のクラスパスで解析し、参照先の API ごとに規則を当てる |
| `port/rules/*.rules` | 型に基づく規則。書式は `TypedRules.java` の先頭を参照 |
| `port/rules/replace-*.txt` | 型を見ない置換。パッケージ名 (`10`)、データの名前 (`20`)、Mixin の注入先 (`30`)、loader (`40`) |
| `port/rules/exclude.txt` | 変換しないファイル |
| `port/compat/src/` | 1.20.1 に無いクラスの代わり (`host` パッケージ) と、移植版だけにあるクラス |
| `port/patches/` | 規則で書けない変更。変換後のソースに対するパッチ |
| `port/FIXES.md` | 本家に無い修正の一覧。本家の更新で同じ問題が直ったら、こちらの修正を消す |
| `port/compat-loader/src/` | loader 側の、1.20.1 に無いクラスの代わりと、1.20.1 だけで要る処理 |
| `port/coremod-api/` | 変換の段階でコアモッドに見せる FML のクラスのうち、本家のものを差し替えるファイル |
| `port/resources/rules/` | リソースの置き場所と中身を変える規則 |
| `port/resources/{runtime,loader}/` | 本家のリソースに重ねるもの (`mods.toml` など) |
| `port/accesstransformer.cfg` | 本家の AT を SRG 名に変換した生成物。追加分は `accesstransformer-extra.cfg` と `at/extra.txt` に書く |
| `testmods/` | 本家のテスト用 Mod (`upstream/testmods`) をこのビルドに合わせてコンパイルする |

### jar ができるまで

本家のソースを変換してパッチを当て、JDK 21 でコンパイルします。そのあとは次の順です。

1. 1.7.10 などのクラスの代わりになるクラスを public にする (`widenShimClasses`、本家と同じ処理)。
2. リソースを変換する。Mixin の設定ファイルは、変換後に残っている Mixin だけにし、設定に無い Mixin を足す。
3. 名前を SRG に変える (`reobfJar`)。リフレクションで使う名前の対応表は `srg-members.tsv` として jar に入れる。
4. Java 21 の class を JvmDowngrader で Java 17 に変える (`gradle/downgrade.gradle`)。
5. loader、runtime、旧バージョンのライブラリを 1 つの jar にまとめる (`bundleJar`)。

Forge 1.20.1 の Mixin (0.8.5) はインターフェースへの注入を受け付けません。インターフェースの Mixin では `Inject` を `mixinplugin.interfaces.Inject` に置き換え、`InterfaceInjectors` が代わりに注入します。使えるのは `HEAD` と `RETURN` だけです。

## ビルド

JDK 21 が必要です。

```sh
git submodule update --init --depth 1
tools/upstream-classpath.sh   # 最初の 1 回だけ。1.21.1 の逆コンパイルに数分かかる
./gradlew bundleJar           # build/dist/ に jar ができる
```

本家のソースは `upstream/` の submodule のまま編集せず、1.20.1 との違いだけを `port/` に置いています。違いは `port/rules` の規則、`port/compat` の互換クラス、`port/patches` のパッチの順に検討します。

## 動作の確認

`run-server/` に Forge 1.20.1 の専用サーバーをインストールし、`run-server/eula.txt` を用意しておきます。

```sh
./gradlew bundleJar check     # ビルドと SRG Mixin ベースライン検証 (checkMixins; インストール済みの JDK 24+ を使い、無い場合は Gradle が自動取得) を実行する
tools/check-mixins.sh         # パッケージ済み jar の Mixin を SRG と照合する (新規欠落で失敗; --update-baseline で更新)
tools/smoke-test.sh           # Forge 1.20.1 専用サーバーで起動スモーク確認を行う (初回は run-smoke/ に自動導入)
./gradlew bundleJar :testmods:legacy1710Jar
tools/server-test.sh          # サーバーを起動し、自己テストの結果を表示する
python tools/client-test.py   # インストール済みのクライアントで表示の自己テストを実行する
```

## ライセンス

MIT License です。本家の Legacy Connector は KyleBeep、Forge 1.20.1 への移植の一部は [Legacy Connector For Forge](https://github.com/kaitu710-7878/legacy-connector-for-forge) の開発者によるものです。同梱ライブラリの一覧は [port/BUNDLED_LIBRARIES.md](port/BUNDLED_LIBRARIES.md) にあります。
