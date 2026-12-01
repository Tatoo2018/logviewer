# LogViewer (`logviewerpj`)

開発中ベータ版
Java ベースのログ閲覧アプリケーションです。コア処理、サーブレット（WAR / 組み込み Tomcat 実行）、および Swing ランチャーの 3 つのサブプロジェクトで構成された Gradle マルチプロジェクトです。

![WEB画面](doc/images/image1.png)

## ドキュメント・ビルド成果物（GitHub Pages）

GitHub Pages で Javadoc とビルド成果物（JAR / WAR）を公開しています。

| 対象 | URL | 公開内容・位置づけ（Javadoc / JAR / WAR） |
| :--- | :--- | :--- |
| **ポータルTOP** | [https://tatoo2018.github.io/logviewer/](https://tatoo2018.github.io/logviewer/) | プロジェクト概要、GitHub リポジトリ案内、各ブランチページへの入口 |
| **main ブランチ** | [https://tatoo2018.github.io/logviewer/main/](https://tatoo2018.github.io/logviewer/main/) | 安定版・リリース基準 |
| **develop ブランチ** | [https://tatoo2018.github.io/logviewer/develop/](https://tatoo2018.github.io/logviewer/develop/) | 開発中の最新状態 |

各ブランチのページから `logviewer-core` の Javadoc 閲覧や、ビルド済みの JAR / WAR ファイルのダウンロードが可能です。 **develop ブランチ**: [https://tatoo2018.github.io/logviewer/develop/](https://tatoo2018.github.io/logviewer/develop/)（開発中の最新状態を反映した Javadoc および JAR / WAR 成果物）

## プロジェクト構成

```text
logviewerpj/
├── .github/workflows/       # GitHub Actions による自動ビルド・テスト設定
├── .idea/                    # IntelliJ IDEA 共有実行構成
├── logviewer-core/          # ログ解析・読み込みなどのコアライブラリ
├── logviewer-servlet/       # Web UI・サーブレット（WAR / 組み込み Tomcat 起動）
└── logviewer-testluncher/   # ローカル検証・起動用 Swing アプリケーション（Fat JAR）
```

## 前提環境

- **JDK**: Java 17（Gradle Toolchain で Java 17 を指定）
- **ビルドツール**: Gradle Wrapper（同梱の `./gradlew` を使用）

## ビルドとテスト

プロジェクトルートで以下のコマンドを実行します。

```bash
# クリーンビルドおよび全モジュールのテスト実行
./gradlew clean build

```

ビルド完了後、各サブプロジェクトの `build/libs/` 配下に以下の成果物が生成されます。

- `logviewer-core/build/libs/logviewer-core.jar`
- `logviewer-servlet/build/libs/logviewer-servlet-1.0-SNAPSHOT.war`（外部 Tomcat 等へのデプロイ用）
- `logviewer-testluncher/build/libs/logviewer-testluncher-1.0-SNAPSHOT-all.jar`（実行可能 Fat JAR）

## 起動方法

### 1. 組み込み Tomcat で起動する（`:logviewer-servlet`）

起動後URL: [http://localhost:8080/](http://localhost:8080/)

```bash
./gradlew :logviewer-servlet:run
```

IntelliJ IDEA を使用する場合は、`.run/` 配下の共有実行構成（`logviewerpj [:logviewer-servlet:run]`）をツールバーから選択して実行できます。

### 2. Swing ランチャーから起動する(動作確認用)（`:logviewer-testluncher`）

![テスト用ランチャー](doc/images/image2.png)

ビルド済みの実行可能 JAR を直接起動します。

```bash
java -jar logviewer-testluncher/build/libs/logviewer-testluncher-1.0-SNAPSHOT-all.jar
```

または Gradle の `run` タスクからも起動できます。

```bash
./gradlew :logviewer-testluncher:run
```

### 3. 外部サーブレットコンテナへデプロイする

`./gradlew :logviewer-servlet:war` で生成された `logviewer-servlet/build/libs/logviewer-servlet-1.0-SNAPSHOT.war` を Tomcat 11 等の `webapps/` に配置して起動します。

