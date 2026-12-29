# AWS の全サービスを一括生成する

[aws/api-models-aws](https://github.com/aws/api-models-aws/tree/2db75858fb106a3570a7f936172e785c7b2f12c1/models) の 457 サービスに、[削除前の同リポジトリ](https://github.com/aws/api-models-aws/tree/b62fee37db08daa9e8155b8217b59c755bf40ea0/models) から `lookoutequipment` と `proton` を加える。
計 459 件のモデルと [Smithy 1.75.1](https://github.com/smithy-lang/smithy/tree/1.75.1) の trait 定義を使う。
`sdk` サブプロジェクトが `core` と `aws` を読み込み、Smithy Build でサービス別に Pome を生成する。
一括生成用のコードは[配布する 2 つの JAR](../README.md#開発) に含めない。

## 生成内容と制約

各サービスに [AWS SDK 向けの設定](generation.md#aws-sdk-向けの設定)を適用し、型、エラー、`effect`、HTTP クライアントを生成する。
通常の設定では SigV4 の対象を 7 操作に限定する。
一括生成では複数のプロトコルを宣言したサービスでも自動選択し、[標準型や列挙子との衝突](generation.md#aws-sdk-の識別子)を回避する。
生成したクライアントの実行には `aws-emela-runtime` のエンドポイント解決や署名の拡張が必要になる。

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

リポジトリのルートに `aws-models/` と `traits/` を用意する。
`aws-models/` には各サービスの JSON を、`traits/` には [検証スクリプト](../scripts/verify-aws.sh) と同じモジュールの `.smithy` ファイルを置く。

```sh
sbt sdk/generate
```

既定では `sdk/target/generated/` に出力し、再実行時に生成ファイルを上書きする。
別の場所を使う場合は環境変数で絶対パスを指定する。
`SDK_OUTPUT` を指定する場合は、既存ファイルの上書きを防ぐため、未作成のディレクトリを指定する。

```sh
AWS_MODELS="$PWD/inputs/aws-models" SMITHY_TRAITS="$PWD/inputs/traits" SDK_OUTPUT="$PWD/target/aws-sdk" \
  sbt sdk/generate
```

JSON ファイルごとに独立した Smithy Build の projection を作り、共通の trait 定義とそのサービスのモデルを読み込む。
`emela` プラグインにはサービスの完全な ID、`"module": "sdk"`、`"awsSdk": true`、ファイル名由来の `pomeService` を渡す。
操作の絞り込みは行わない。
たとえば `s3.json` からは出力先の `s3/` に `Pome.toml`、`src/lib.emel`、`src/types.emel` を生成する。
全サービスの検証後に、サービス名、モジュール名、操作数をサービス名順で `scripts/services.txt` に出力する。

## 生成時の検証範囲

各サービスで 3 ファイルの出力パスと、生成された `effect` の操作数を確認する。
[TopDownIndex](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-model/src/main/java/software/amazon/smithy/model/knowledge/TopDownIndex.java) でサービスから参照できる操作を resource 経由も含めて数え、サービスごとに生成結果と照合する。
入力モデルが空の場合や、入力モデル数と生成したサービス数が一致しない場合も失敗する。
[HealthLake](https://github.com/aws/api-models-aws/blob/2db75858fb106a3570a7f936172e785c7b2f12c1/models/healthlake/service/2017-07-01/healthlake-2017-07-01.json) に含まれる、サービスが参照しない別名前空間の操作定義 5 件は集計から除く。

失敗があるか件数が合わない場合はコマンドが失敗する。
`sbt sdk/generate` を直接実行した場合は途中の出力が残るため、成功時の出力だけを利用する。
この検証の対象はソースの生成までで、Emela のコンパイルや実サービスとの通信は含まない。

## 生成した SDK を Emela で検証する

Emela 0.29.2、Node.js と、`resolve_rules`、`checksum_headers`、`sign_unsigned` を実装したローカルの `aws-emela-runtime` を用意する。
`AWS_EMELA_RUNTIME` には `sigv4/` を含むランタイムのルートを指定する。
通常の [STS 結合テスト](verification.md#ランタイムとの結合)で使用した旧版には、これらの拡張がない。

リポジトリのルートで、`sbt sdk/generate` が出力したディレクトリを各スクリプトに渡す。
`scripts/verify-aws.sh` は出力を削除するため、[取得済みのモデルから生成する](#取得済みのモデルから生成する)手順で出力を残しておく。

```sh
export AWS_EMELA_RUNTIME=/path/to/aws-emela-runtime
scripts/check-aws.sh sdk/target/generated
scripts/test-aws.sh sdk/target/generated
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
