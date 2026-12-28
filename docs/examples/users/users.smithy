$version: "2"

namespace example.users

service UserService {
    version: "2026-01-01"
    operations: [GetUser]
}

operation GetUser {
    input: GetUserInput
    output: GetUserOutput
    errors: [UserNotFound]
}

structure GetUserInput {
    @required
    id: String
}

structure GetUserOutput {
    @required
    user: User
}

structure User {
    @required
    id: String
    @required
    name: String
    email: String
}

@error("client")
structure UserNotFound {
    @required
    message: String
}
