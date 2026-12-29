# 実装の検証と完了条件

[設計](design.md) のサービス契約には手書きの参照実装を用意した。生成後は同じ利用コードを変更せずに動かせることを確認する。生成したクライアントの HTTP テストまでを完了条件とする。設定とエラーの具体例は [HTTP クライアント仕様](http.md) に基づく。

## 今すぐ実行できる例

リポジトリルートで Emela 0.29.2 と Node.js を使う。

```sh
(cd docs/examples/users && emela pome install)
emela check docs/examples/users
emela test docs/examples/users
```

| ファイル | 役割 |
| --- | --- |
| [users.smithy](examples/users/users.smithy) | 契約生成用の入力。[サービス指定](generation.md#生成対象と設定)のみ |
| [http.smithy](examples/users/http.smithy) | HTTP 生成用に同じモデルを拡張した別入力。上のファイルと同時に読み込まない |
| [src/user_service_types.emel](examples/users/src/user_service_types.emel) | 入出力型、User、エラー型の宣言例 |
| [src/user_service.emel](examples/users/src/user_service.emel) | 生成する effect の見本 |
| [src/main.emel](examples/users/src/main.emel) | アプリケーションと利用者が用意した 3 つのモック。生成対象外 |
| [Pome.toml](examples/users/Pome.toml) | 例を動かすプロジェクト設定。生成対象外 |

`success` は `"Kanaru"` を返すこと、`missing` は `UserNotFound` の発生とメッセージを検証する。
`offline` は操作名 `GetUser` と `Transport` を検証する。
3 件成功しても、Smithy プラグインの出力や実通信まで確認したことにはならない。

## プラグインの受け入れテスト

MUnit の `EmelaPluginSuite` でサービス検出のテストを残す。各入力を Smithy 1.75.1 のモデルとして個別に組み立て、モデルの検証失敗とプラグインの生成失敗を区別する。新しい [MockManifest](https://github.com/smithy-lang/smithy/blob/1.75.1/smithy-build/src/main/java/software/amazon/smithy/build/MockManifest.java) に出力し、ファイル一覧を相対化して比較する。`getFileString` で本文を検査する。

| 入力・操作 | 合格条件 |
| --- | --- |
| 空モデル、既定設定 | 公開名 `emela` から検出でき、ファイル 0 件 |
| users.smithy | `user_service_types.emel` と `user_service.emel` の 2 件のみ。見本と同じ公開型・関数名・型引数・エラーを持つ |
| 同じモデルを 2 回生成。モデルのファイル登録順も反転 | 出力先と全ファイルのバイト列が一致する |
| 複数サービス、resource 経由の操作、同じ型を参照する入出力 | 選択したサービスの操作だけが一度ずつ現れ、共有型の宣言は SDK ごとに 1 件 |
| 共通と個別に同じエラーを指定 | 操作の fails 内の該当型は 1 件。別サービスの共通エラーは含まない |
| 任意の相互参照、自己参照する list を介した木 | 無限展開しない。サービス固有の型モジュール内の参照だけで解決し、循環 import がない |
| 別サービスが異なる namespace の Status を参照 | 別々に生成し、[同じアプリで両方の Status を参照](generation.md#同じ名前の型を区別する方法)できる |
| 1 サービス内で Smithy の rename を指定 | 宣言と参照で同じ指定名を使い、shape ID と通信値は維持する |
| `@input` あり・なし、`@default`、`@clientOptional`、`@sparse` | [省略可能性](generation.md#省略可能性)の表どおり。例の id は `@input` 追加時だけ Option になる |
| 未対応の型、重複するモジュール名、無効な設定 | 原因と対象が分かる診断。書き込んだファイルは 0 件 |
| http.smithy と HTTP 設定 | 出力先は同じ 2 ファイル。サービス側にクライアントと設定型が加わる。[送受信の表](http.md#一往復の契約)の全ケースを汎用 HTTP ライブラリのテスト用 handler で検証 |
| users.smithy と HTTP 設定 | `example.users#GetUser` の HTTP 情報不足を報告。暗黙に GET を選ばない |

対象サービス ID の誤り、単純型のラップ、数値の境界値、未知の列挙値、union のタグ数、Unit 入出力も [型と命名の規則](generation.md#型と命名の規則) に沿って正常・異常ケースを追加する。

### ランタイムとの結合

- 汎用 HTTP ライブラリは Smithy と AWS への依存なしでビルドする。ローカルのエコーサーバーにバイト列 `00 FF 80` を送り、受信結果との完全一致を検証する。SDK 側でも CBOR と blob の本文が UTF-8 変換を経ずに届くことを検証する。
- 7 プロトコルそれぞれで、生成したクライアントの送信内容、正常応答、モデルエラーを検証する。以下の GetUser は restJson1 の例。
- AWS ランタイムを依存に含めない自作 API のクライアントをコンパイルする。
  AWS 向けには固定の認証情報と時計を使い、実際の AWS へ送信せずに検証する。
  `sbt test` の後に `AWS_EMELA_RUNTIME=/path/to/aws-emela-runtime sh src/test/emela/verify.sh` を実行すると、通常の結合テストに加えて STS の署名、応答、期限切れ時の送信停止を検証する。
  検証に使ったランタイムは `410fe69fdaad049936c406bbd0d1fd8dd1e4d234`。
- `"awsSdk": true` で生成したクライアントの検証には、拡張版のランタイムを使う。
  [全サービスの型検査と STS・S3 の結合テスト](aws-generation.md#生成した-sdk-を-emela-で検証する)を参照。
- AWS ランタイム側で、自動探索は環境変数、共有プロファイル、ECS、EC2 の取得元をそれぞれテスト用の値や応答に置き換えて検証する。

### 境界条件

| ケース | 合格条件 |
| --- | --- |
| service 未指定の非空モデル、別種の ID、存在しない ID、未知キー | 設定キーと原因を報告。書き込み 0 件 |
| restJson1 宣言あり、protocol 省略 | 明示指定時と同じクライアントを生成 |
| 通常の生成でプロトコルの競合、複数宣言で選択なし、未対応の認証方式、ストリーム | 原因を明示し、契約のみの生成に切り替えない |
| 同名サービスを個別生成、片方に `module: "admin_users"` | ファイル名、型 import が一致し、両 SDK の User を修飾名で参照できる |
| `type` と `typeValue` が同じ構造体にある | エスケープ後の衝突を両方の member ID とともに報告 |
| 同じ 400 の異なるモデルエラー | ヘッダー、本文の `__type`、`code` を別々に試し、該当するエラーに変換。識別子なしは `UnknownServiceError(400, None)` |
| 省略値、既定値、sparse の null、元の列挙値、jsonName | リクエストと応答を別々の固定データで比較。生成器自身の往復だけを正解にしない |
| JSON timestamp、blob、浮動小数点数 | 1.25 秒を 1250 ms、`"AQI="` を 2 バイト、`"Infinity"` を正の無限大として変換 |
| パス、クエリ、ヘッダー、本文、204 | 同一メンバーの二重送信なし。貪欲ラベルはスラッシュを保持、204 の空本文は Unit として処理 |

### restJson1 のエラー処理

生成した handler にテスト用の応答を渡し、`escape` でエラー型を検査する。
`ClientError` の場合は元の操作名と下表の `kind` の全フィールドを照合する。
送信前の失敗では送信 0 回、通信失敗と応答取得時は 1 回とする。

| 入力・応答 | 期待結果 |
| --- | --- |
| 200、正常な user | `GetUserOutput` |
| 200、user 欠落または JSON 不正 | `Decode(200)` |
| 204、Unit 出力で空本文 | JSON 解析なしで `()` |
| 404、ヘッダーで UserNotFound を識別、正常な message | `UserNotFound` とその message |
| 404、同じヘッダーで JSON 不正または message 欠落 | `Decode(404)` |
| 404、識別子なし、message あり | `UnknownServiceError(404, None)` |
| 400、未知の `example.users#Other:details` | `UnknownServiceError(400, Some("Other"))` |
| 503、識別ヘッダーなし、HTML 本文 | `UnknownServiceError(503, None)` |
| 応答を取得できない通信失敗 | `Transport` |
| 不正な接続先、空ラベル、入力の符号化失敗 | `Input` |
| 認証情報の適用失敗、署名失敗 | `Auth` |

設定時の `Auth.Provider[T]` の取得失敗は操作の呼び出し前に `Auth.ConfigError` として検証する。
Unit 出力と認証が必要な操作は別モデルで検証する。
識別子が競合する場合はヘッダー、`__type`、`code` の順で空文字列と文字列以外を飛ばし、先に選んだ未知の値を後続の既知の値で置き換えない。
照合候補が曖昧な場合は照合処理を単体で検証し、`UnknownServiceError(status, Some(code))` を確認する。
URL、認証情報、入力、本文、下位例外にテスト用の値を入れ、共通エラーに混入しないことも確認する。

## 生成結果の確認

`sbt test` で `MockManifest` の出力を `target/generated` に保存する。
下の手順では `smithy-emela-runtime` v0.1.0 と、HTTP の場合だけ `http-client-emela` v0.1.0 を使う。
HTTP ライブラリの Node.js 実装が外部関数を使うため、テスト用 Pome ではこの依存に限って外部関数を許可する。

```sh
sbt 'testOnly *EmelaPluginSuite'
sh docs/examples/users/verify.sh
sh src/test/emela/verify.sh
```

契約だけの生成で 3 件、HTTP 生成で同じ 3 件と HTTP の 7 件が成功することを確認する。
HTTP テストはパスの符号化、送信回数、不正な入力、通信失敗、正常応答、モデルエラー、未知のエラー、復号失敗を検証する。

`testOnly` で生成テストを明示的に再実行すると、sbt が以前の成功をキャッシュしている場合も出力を更新できる。
`src/test/emela/verify.sh` はプロトコルごとに独立したプロジェクトを作り、固定の送信期待値と応答を使う。
`catalog` は JSON の型変換、URL、ヘッダー、バイナリ、204 応答、同じ 400 のエラー識別を検証する。
`json_ten` と `json_eleven` は AWS JSON の対象名、Content-Type、本文、成功と失敗を検証する。

REST XML と AWS Query、EC2 Query は XML の包絡とエラー、RPC v2 CBOR はバイト列とプロトコルヘッダーを検証する。
`store` では名前空間、属性、平坦化したリスト、CBOR の時刻タグを検査する。
最後に Node.js のローカルサーバーで生成 SDK から送った blob と CBOR のバイト列を比較する。
XML と CBOR の処理上限は本文 16 MiB、深さ 128 に固定している。

`bearer` は設定作成時のトークン検証、認証が不要な操作、認証ヘッダーの重複、設定の再利用を確認する。
`docs/examples/users/verify.sh` では同名のサービスと型を持つ SDK を同じアプリから呼び分け、再帰参照や名前の衝突を含む生成契約も型検査する。
