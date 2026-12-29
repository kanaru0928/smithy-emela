# AWS の全サービスを一括生成する

[固定版の AWS モデル](https://github.com/aws/aws-sdk-go-v2/tree/f2a16bcdd62fa0e69a1c2a386c68e54150b63c9d/codegen/sdk-codegen/aws-models) 459 件と [Smithy 1.75.1](https://github.com/smithy-lang/smithy/tree/1.75.1) の trait 定義を使う。
ルートの `Test / runMain` は `core` と `aws` をクラスパスに含める。
一括生成用の `GenerateAws` はルートのテスト用クラスで、配布する JAR には含めない。
Smithy Build から生成する場合は [2 つの JAR](../README.md#開発) をクラスパスに追加し、`emela` プラグインを設定する。

## 生成内容と制約

各サービスに [AWS SDK 向けの設定](generation.md#aws-sdk-向けの設定)を適用し、型、エラー、`effect`、HTTP クライアントを生成する。
通常の設定では SigV4 の対象を 7 操作に限定する。
一括生成では複数のプロトコルを宣言したサービスでも自動選択し、[標準型や列挙子との衝突](generation.md#aws-sdk-の識別子)を回避する。
生成したクライアントの実行には `aws-emela-runtime` の未公開の拡張が必要になる。

固定版の 20,985 操作について、有効な認証方式に SigV4 があれば優先し、次に HTTP Bearer を選ぶ。
認証方式がない操作は匿名で扱う。

| 認証方式 | 操作数 |
| --- | ---: |
| SigV4 | 20,896 |
| HTTP Bearer | 40 |
| 匿名 | 49 |

上記のうち EventStream を入出力に使う 33 操作にも `effect` の宣言がある。
これらの HTTP handler はストリームの送受信が未実装のため、送信前に `ClientError` の `Input` で失敗する。
ストリーミングの blob は `Bytes` として全体をメモリに保持する。

### 接続先と署名の制約

AppConfig Cloud Extension のローカル HTTP 接続と、CloudFront KeyValueStore で ARN の指定と SigV4a 署名が必須の経路には対応していない。
カスタム URL や追加ヘッダーが必要な一部の接続先にも対応していない。
これらの接続先ではランタイムが `EndpointFailure` を返し、生成したクライアントはリクエストを送信せずに `ClientError` の `Input` を返す。

署名ランタイムは `Content-MD5` ヘッダーが 1 件あればその値を保持する。
指定がなく、チェックサムが必須の操作では、リクエスト本文から値を計算してヘッダーに追加する。

## 取得から生成までを検証する

JDK、sbt、Bash、tar、認証済みの GitHub CLI を用意し、リポジトリのルートで実行する。

```sh
scripts/verify-aws.sh
```

スクリプトは `target/` の一時ディレクトリに入力を取得し、生成を検証する。
終了時に入力と出力の両方を削除する。
AWS へのリクエストは送信しない。

## 取得済みのモデルから生成する

次の例では `inputs/aws-models/` に各サービスの JSON、`inputs/traits/` に [検証スクリプト](../scripts/verify-aws.sh) と同じモジュールの `.smithy` ファイルを用意する。
最後の引数には未作成の出力ディレクトリを指定する。
既存ディレクトリを指定すると、空の場合も処理を開始せずに終了する。

```sh
sbt 'Test / runMain io.github.kanaru0928.smithy.emela.GenerateAws inputs/aws-models inputs/traits target/aws-sdk'
```

モデルをファイル名順に 1 件ずつ読み、サービスの完全な ID、`"module": "sdk"`、`"awsSdk": true` をプラグインに渡す。
たとえば `s3.json` の生成先は `target/aws-sdk/s3/src/sdk.emel` と `target/aws-sdk/s3/src/sdk_types.emel` になる。
各サービスを独立したパッケージとして扱い、生成物はこのリポジトリにコミットしない。

## 生成時の検証範囲

各サービスで 2 ファイルの出力パスと、生成された `effect` の操作数を確認する。
[TopDownIndex](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-model/src/main/java/software/amazon/smithy/model/knowledge/TopDownIndex.java) でサービスから参照できる操作を resource 経由も含めて数え、合計 20,985 操作と照合する。
[HealthLake](https://github.com/aws/aws-sdk-go-v2/blob/f2a16bcdd62fa0e69a1c2a386c68e54150b63c9d/codegen/sdk-codegen/aws-models/healthlake.json) に含まれる、サービスが参照しない別名前空間の操作定義 5 件は集計から除く。

モデルごとの失敗は入力ファイル名とともに報告し、残りのモデルも検査する。
失敗があるか件数が合わない場合はコマンドが失敗する。
`GenerateAws` を直接実行した場合は途中の出力が残るため、成功時の出力だけを利用する。
この検証の対象はソースの生成までで、Emela のコンパイルや実サービスとの通信は含まない。

## 生成した SDK を Emela で検証する

Emela 0.29.2、Node.js と、`resolve_rules`、`checksum_headers`、`sign_unsigned` を実装したローカルの `aws-emela-runtime` を用意する。
`AWS_EMELA_RUNTIME` には `sigv4/` を含むランタイムのルートを指定する。
通常の [STS 結合テスト](verification.md#ランタイムとの結合)で使用した旧版には、これらの拡張がない。

リポジトリのルートで、`GenerateAws` が出力したディレクトリを各スクリプトに渡す。
`scripts/verify-aws.sh` は出力を削除するため、[取得済みのモデルから生成する](#取得済みのモデルから生成する)手順で出力を残しておく。

```sh
export AWS_EMELA_RUNTIME=/path/to/aws-emela-runtime
scripts/check-aws.sh target/aws-sdk
scripts/test-aws.sh target/aws-sdk
```

両スクリプトは `target/` に一時プロジェクトを作り、[共通の設定](../scripts/aws-project.sh)でランタイムと `sigv4` をローカルのパスに置き換えて `emela pome install` を実行する。
ほかの依存パッケージの取得にはネットワーク接続が必要になる場合がある。

- [check-aws.sh](../scripts/check-aws.sh) は指定先の各サービスで `emela check` を実行する。
  サービス別の結果とエラー・警告件数を標準出力に、診断の詳細を標準エラー出力に記録する。
  失敗したサービスがあっても最後まで検査し、失敗が 1 件以上あれば終了コードは 0 以外になる。
- [test-aws.sh](../scripts/test-aws.sh) は STS と S3 の順に `emela check` と `emela test` を実行し、最初の失敗で停止する。
  固定の認証情報、時計、テスト用 HTTP handler を使い、実際の AWS へは送信しない。
  [STS](../src/test/emela/aws/sts_test.emel) では `GetCallerIdentity` の接続先、署名、Query 本文、XML 応答を検証する。
  匿名操作の `AssumeRoleWithWebIdentity` では、本文に Web ID トークンを含め、署名や AWS のセッショントークンをヘッダーに付けないことを確認する。
  [S3](../src/test/emela/aws/s3_test.emel) では `GetObject` の URL、署名、バイナリ応答と、`SelectObjectContent` の送信前の失敗を検証する。
