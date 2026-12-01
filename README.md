# LogViewer (`logviewerpj`)

開発中ベータ版
Java ベースのログ閲覧アプリケーションです。コア処理、サーブレット（WAR / 組み込み Tomcat 実行）、および Swing ランチャーの 3 つのサブプロジェクトで構成された Gradle マルチプロジェクトです。

![WEB画面](doc/images/image1.png)

## ドキュメント・ビルド成果物（GitHub Pages）

GitHub Pages で Javadoc とビルド成果物（JAR / WAR）を公開しています。

| 対象 | URL | 公開内容・位置づけ（Javadoc / JAR / WAR） |
| :--- | :--- | :--- |
| **ポータルTOP** | [https://tatoo2018.github.io/logviewer/](https://tatoo2018.github.io/logviewer/) | プロジェクト概要、GitHub リポジトリ案内、各ブランチページへの入口 |
| **main** | [https://tatoo2018.github.io/logviewer/main/](https://tatoo2018.github.io/logviewer/main/) | 安定版・リリース基準 |
| **develop** | [https://tatoo2018.github.io/logviewer/develop/](https://tatoo2018.github.io/logviewer/develop/) | 開発中の最新状態 |

各ブランチのページから `logviewer-core` の Javadoc 閲覧や、ビルド済みの JAR / WAR ファイルのダウンロードが可能です。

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

---

# English

# LogViewer (`logviewerpj`)

Beta (In Development)
A Java-based log viewing application structured as a Gradle multi-project with three subprojects: core processing, servlet (WAR / embedded Tomcat execution), and a Swing launcher.

![Web UI](doc/images/image1.png)

## Documentation and Build Artifacts (GitHub Pages)

Javadoc and build artifacts (JAR / WAR) are published on GitHub Pages.

| Target | URL | Published Content & Role (Javadoc / JAR / WAR) |
| :--- | :--- | :--- |
| **Portal Top** | [https://tatoo2018.github.io/logviewer/](https://tatoo2018.github.io/logviewer/) | Project overview, GitHub repository link, and entry points for each branch |
| **main** | [https://tatoo2018.github.io/logviewer/main/](https://tatoo2018.github.io/logviewer/main/) | Stable / release baseline |
| **develop** | [https://tatoo2018.github.io/logviewer/develop/](https://tatoo2018.github.io/logviewer/develop/) | Latest development state |

From each branch page, you can browse the `logviewer-core` Javadoc and download built JAR and WAR files.

## Project Structure

```text
logviewerpj/
├── .github/workflows/       # GitHub Actions workflows for automated build and test
├── .idea/                   # Shared IntelliJ IDEA run configurations
├── logviewer-core/          # Core library for log parsing, reading, and utilities
├── logviewer-servlet/       # Web UI and servlet (WAR / embedded Tomcat startup)
└── logviewer-testluncher/   # Swing application for local verification and startup (Fat JAR)
```

## Prerequisites

- **JDK**: Java 17 (configured via Gradle Toolchain for Java 17)
- **Build Tool**: Gradle Wrapper (use the included `./gradlew`)

## Build and Test

Run the following command from the project root:

```bash
# Clean build and run tests across all subprojects
./gradlew clean build
```

After a successful build, artifacts are generated under each subproject's `build/libs/` directory:

- `logviewer-core/build/libs/logviewer-core.jar`
- `logviewer-servlet/build/libs/logviewer-servlet-1.0-SNAPSHOT.war` (for deployment to external servlet containers such as Tomcat)
- `logviewer-testluncher/build/libs/logviewer-testluncher-1.0-SNAPSHOT-all.jar` (executable Fat JAR)

## Running the Application

### 1. Run with Embedded Tomcat (`:logviewer-servlet`)

URL after startup: [http://localhost:8080/](http://localhost:8080/)

```bash
./gradlew :logviewer-servlet:run
```

If you use IntelliJ IDEA, you can select and run the shared run configuration (`logviewerpj [:logviewer-servlet:run]`) under `.run/` from the toolbar.

### 2. Run from Swing Launcher for Verification (`:logviewer-testluncher`)

![Test Launcher](doc/images/image2.png)

Launch the built executable JAR directly:

```bash
java -jar logviewer-testluncher/build/libs/logviewer-testluncher-1.0-SNAPSHOT-all.jar
```

Or run via the Gradle `run` task:

```bash
./gradlew :logviewer-testluncher:run
```

### 3. Deploy to an External Servlet Container

Deploy `logviewer-servlet/build/libs/logviewer-servlet-1.0-SNAPSHOT.war` (generated by `./gradlew :logviewer-servlet:war`) into the `webapps/` directory of Tomcat 11 or another servlet container and start it.
