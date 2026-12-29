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
[一括生成の手順](docs/aws-generation.md)に従い、`sbt sdk/generate` を実行するとサービスごとに Pome を生成します。
操作ごとに SigV4、Bearer、匿名のいずれかを選択します。
生成したクライアントには `aws-emela-runtime` のエンドポイント解決や署名の拡張が必要です。
EventStream の 33 操作は呼び出すと送信前に失敗し、ストリーミングの blob は全体をメモリに保持します。

### GitHub Actions での利用

次のステップを追加すると、後続のステップで生成器のディレクトリを `SMITHY_EMELA`、バージョンを `SMITHY_EMELA_VERSION`（例 `v0.1.0`）から取得できます。
JDK と sbt は別途用意してください。

```yaml
- uses: kanaru0928/smithy-emela@v0.1.0
```

## 開発

JDK と sbt を用意し、リポジトリのルートで実行します。動作確認環境は JDK 25、sbt 2.1.4 です。

```sh
sbt test
sbt package
```

テストはプラグインの検出、モデルの変換、生成ファイルのパスと内容、失敗時の診断を検証します。
`sbt package` で作成した JAR のうち、配布するのは次の 2 つです。
結合テスト用の `root` と AWS SDK 生成用の `sdk` は配布対象から除外しています。
依存ライブラリは同梱されません。

| sbt プロジェクト | JAR | 機能 |
| --- | --- | --- |
| `core` | `smithy-emela` | 型、エラー、`effect`、REST JSON、RPC v2 CBOR、HTTP Bearer 認証 |
| `aws` | `smithy-aws-emela` | AWS SDK 生成、SigV4、REST XML、AWS JSON、AWS Query、EC2 Query |

汎用プラグインだけをビルドする場合は `sbt core/package` を実行します。

## Smithy Build での設定

`smithy-emela` の JAR と実行時依存ライブラリを Smithy Build のクラスパスに追加し、`smithy-build.json` で有効にします。
AWS 拡張の機能を使う場合は同じバージョンの `smithy-aws-emela` の JAR も追加します。
拡張は自動検出され、プラグイン名は `emela` のままです。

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
