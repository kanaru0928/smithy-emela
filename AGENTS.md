# smithy-emela 開発ガイド

## 目的と構成

Smithy モデルから Emela のソースコードを生成する Smithy Build プラグイン。実装は Scala 3、ビルドは sbt、テストは MUnit を使う。バージョンは `build.sbt` と `project/build.properties` を参照する。

- `src/main/scala/io/github/kanaru0928/smithy/emela/EmelaPlugin.scala` がエントリーポイント。公開名は `emela`。
- `src/main/resources/META-INF/services/software.amazon.smithy.build.SmithyBuildPlugin` に実装クラスの完全修飾名を登録する。クラスの移動や改名時は登録も更新する。
- `src/test/scala` の `EmelaPluginSuite` で Smithy による検出と実行を検証する。

## 作業方針

- 作業前に `git status --short` と関連ファイルを確認し、既存の変更を保全する。複数工程の変更では完了条件と検証方法を先に示す。
- Smithy の API は採用バージョンの公式ソースで確認する。Emela の型対応や命名規則が未確定で出力に影響する場合、実装前に確認する。新規依存の追加や互換性に関わる変更も事前に確認する。
- 生成処理では `PluginContext` からモデルと設定を受け取り、出力は `FileManifest` を通す。同じ入力から同じファイルと内容を生成できるよう、順序を明示する。
- 生成機能を追加するときは、最小の Smithy モデルと `MockManifest` を使い、出力パスと内容をテストする。現在の出力なしの検証は仕様に合わせて更新し、プラグインの検出は引き続き検証する。

## GitHub

- PR タイトルは英語で書く。

## 検証と報告

差分を確認して `sbt test` を実行する。ビルド設定やサービス登録を変更した場合は `sbt package` も実行し、JAR に登録ファイルと実装クラスが入っていることを確認する。結果と未確認事項は日本語で簡潔に報告する。
