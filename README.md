# smithy-emela

Smithy モデルから Emela のソースコードを生成するための Smithy Build プラグインです。
指定したサービスの型、エラー、操作を表す `effect` を生成します。
REST JSON、REST XML、AWS JSON 1.0・1.1、AWS Query、EC2 Query、RPC v2 CBOR の [HTTP クライアント](docs/http.md) も生成できます。
通常の生成では未対応のプロトコルやバインディングを検出すると、ファイルを書き込まずに診断を返します。

生成した契約は [smithy-emela-runtime](https://github.com/kanaru0928/smithy-emela-runtime) の共通エラー `ClientError` を使います。
モデルエラーは個別の型として生成され、`escape` で共通エラーと区別できます。
複数の SDK で同じ `ClientError` を捕捉し、`kind` から [失敗の種類](docs/http.md#応答と失敗) を判別できます。
HTTP クライアントには [http-client-emela](https://github.com/kanaru0928/http-client-emela) も必要です。
XML と Query には `xml-emela` v0.2.1、RPC v2 CBOR には `cbor-emela` v0.1.0 を直接依存に追加します。
[HTTP Bearer 認証](docs/design.md#認証) を使えます。
既定の設定では AWS SigV4 は [対応する 7 操作](docs/design.md#aws-sigv4) で `aws-emela-runtime` を使います。
公開版のランタイムを使った[検証手順](docs/verification.md#生成結果の確認)を用意しています。

## AWS SDK の生成

[`"awsSdk": true` の設定](docs/generation.md#aws-sdk-向けの設定)で、固定版の AWS モデル 459 サービス、20,985 操作を対象に SDK のソースを生成できます。
[一括生成の手順](docs/aws-generation.md)では、操作ごとに SigV4、Bearer、匿名のいずれかを選択します。
生成したクライアントには `aws-emela-runtime` の未公開の拡張が必要です。
EventStream の 33 操作は呼び出すと送信前に失敗し、ストリーミングの blob は全体をメモリに保持します。

## 開発

JDK と sbt を用意し、リポジトリのルートで実行します。動作確認環境は JDK 25、sbt 2.1.4 です。

```sh
sbt test
sbt package
```

テストはプラグインの検出、モデルの変換、生成ファイルのパスと内容、失敗時の診断を検証します。
パッケージにはプラグイン本体とサービス登録ファイルが含まれます。
依存ライブラリは同梱されません。

## Smithy Build での設定

プラグインの JAR と実行時依存ライブラリを Smithy Build のクラスパスに追加し、`smithy-build.json` で有効にします。

```json
{
  "version": "1.0",
  "sources": ["docs/examples/users/users.smithy"],
  "plugins": {
    "emela": { "service": "example.users#UserService" }
  }
}
```

この例では `user_service.emel` と `user_service_types.emel` を出力します。
両方を Emela プロジェクトの `src/` に配置してください。
`operations` に完全な操作 ID の配列を指定すると、対象を絞り込めます。
ファイル名の共通部分は `module` で変更できます。
詳しくは[生成規則](docs/generation.md)を参照してください。

登録方法の詳細は [Smithy のコード生成プラグイン開発ガイド](https://smithy.io/2.0/guides/building-codegen/creating-codegen-repo.html) を参照してください。
