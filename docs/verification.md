# 実装の検証と完了条件

[設計](design.md) のサービス契約には手書きの参照実装を用意した。生成後は同じ利用コードを変更せずに動かせることを確認する。生成したクライアントの HTTP テストまでを完了条件とする。設定とエラーの具体例は [HTTP クライアント仕様](http.md) に基づく。

## 今すぐ実行できる例

リポジトリルートで Emela 0.29.2 と Node.js を使う。プラグインの実装や実サーバーは不要。

```sh
emela check docs/examples/users
emela test docs/examples/users
```

| ファイル | 役割 |
| --- | --- |
| [users.smithy](examples/users/users.smithy) | 契約生成用の入力。[サービス指定](generation.md#生成対象と設定)のみ |
| [http.smithy](examples/users/http.smithy) | HTTP 生成用に同じモデルを拡張した別入力。上のファイルと同時に読み込まない |
| [src/user_service_types.emel](examples/users/src/user_service_types.emel) | 入出力型、User、エラー型の宣言例 |
| [src/user_service.emel](examples/users/src/user_service.emel) | 生成する effect の見本 |
| [src/main.emel](examples/users/src/main.emel) | アプリケーションと利用者が用意した 2 つのモック。生成対象外 |
| [Pome.toml](examples/users/Pome.toml) | 例を動かすプロジェクト設定。生成対象外 |

`success` は `"Kanaru"` を返すこと、`missing` は `UserNotFound` の発生とメッセージを検証する。2 件成功しても、Smithy プラグインの出力や実通信まで確認したことにはならない。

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
- AWS ランタイムを依存に含めない自作 API のクライアントをコンパイルする。AWS 向けには ClientConfig にテスト用 Provider を渡し、実際の認証情報を使わず署名処理との接続を検証する。
- AWS の自動探索は環境変数、共有プロファイル、ECS、EC2 の取得元をそれぞれテスト用の値や応答に置き換えて検証する。

### 境界条件

| ケース | 合格条件 |
| --- | --- |
| service 未指定の非空モデル、別種の ID、存在しない ID、未知キー | 設定キーと原因を報告。書き込み 0 件 |
| restJson1 宣言あり、protocol 省略 | 明示指定時と同じクライアントを生成 |
| プロトコルの競合、複数宣言で選択なし、未対応の認証方式、ストリーム | 原因を明示し、契約のみの生成に切り替えない |
| 同名サービスを個別生成、片方に `module: "admin_users"` | ファイル名、型 import が一致し、両 SDK の User を修飾名で参照できる |
| `type` と `typeValue` が同じ構造体にある | エスケープ後の衝突を両方の member ID とともに報告 |
| 同じ 400 の異なるモデルエラー | ヘッダー、本文の `__type`、`code` を別々に試し、該当するエラーに変換。識別子なしは ClientError |
| 省略値、既定値、sparse の null、元の列挙値、jsonName | リクエストと応答を別々の固定データで比較。生成器自身の往復だけを正解にしない |
| JSON timestamp、blob、浮動小数点数 | 1.25 秒を 1250 ms、`"AQI="` を 2 バイト、`"Infinity"` を正の無限大として変換 |
| パス、クエリ、ヘッダー、本文、204 | 同一メンバーの二重送信なし。貪欲ラベルはスラッシュを保持、204 の空本文は Unit として処理 |

## 生成結果の確認

以下の手順は `Std.Http` 版の見本用。汎用 HTTP ライブラリの導入後は、テストプロジェクトの `Pome.toml` に直接利用する依存を追加し、`client_test.emel` を新しい通信 API に移植して同じ 5 ケースを実行する。現行の見本だけでは汎用ライブラリとの結合を確認できない。

MUnit から [http.smithy](examples/users/http.smithy) だけを読み込み、[設定ファイル](examples/users/smithy-build.json) の `plugins.emela` を PluginContext に渡す。出力を検査してから、空の一時ディレクトリに manifest の 2 ファイルを書き出す。次の例で `GENERATED` はその出力先を指す。見本側の型とサービスをコピーしない。

```sh
set -eu
: "${GENERATED:?Set GENERATED to the manifest root}"
example=docs/examples/users
work=$(mktemp -d)
mkdir -p "$work/src" "$work/test"
cp "$example/Pome.toml" "$work/"
cp "$example/src/main.emel" "$work/src/"
cp "$GENERATED/user_service_types.emel" "$GENERATED/user_service.emel" "$work/src/"
cp "$example/client_test.emel" "$work/test/"
emela check "$work"
emela test "$work"
```

契約の 2 件と HTTP の 5 件、計 7 件の成功を確認する。契約のみの入力では client_test.emel を配置せず 2 件を確認する。別モデルでも全生成モジュールを import して検証する。

`sbt test` で上表の生成テストも通す。ビルド設定やサービス登録が変わった場合は `sbt package` と JAR 内のサービス登録・実装クラスを確認する。実行可能な 7 件は GetUser の最小例を対象にしており、上表の全ケースと生成結果の検証がそろって完了となる。
