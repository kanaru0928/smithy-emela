# smithy-emela

Smithy モデルから Emela のソースコードを生成するための Smithy Build プラグインです。現在は `emela` という名前で検出・実行できる雛形です。コード生成は未実装で、実行してもファイルは出力されません。

## 開発

JDK と sbt を用意し、リポジトリのルートで実行します。動作確認環境は JDK 25、sbt 2.1.4 です。

```sh
sbt test
sbt package
```

テストは Smithy のサービス検出機構から `emela` を取得し、空のモデルで実行します。パッケージにはプラグイン本体とサービス登録ファイルが含まれます。依存ライブラリは同梱されません。

## Smithy Build での設定

プラグインの JAR と実行時依存ライブラリを Smithy Build のクラスパスに追加し、`smithy-build.json` で有効にします。

```json
{
  "version": "1.0",
  "plugins": {
    "emela": {}
  }
}
```

登録方法の詳細は [Smithy のコード生成プラグイン開発ガイド](https://smithy.io/2.0/guides/building-codegen/creating-codegen-repo.html) を参照してください。
