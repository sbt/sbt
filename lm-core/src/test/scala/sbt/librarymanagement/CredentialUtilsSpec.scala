package sbt.librarymanagement

import sbt.io.IO
import verify.BasicTestSuite

object CredentialUtilsSpec extends BasicTestSuite:
  private def withCredentials[A](content: String)(f: CredentialUtils.LoadedCredentials => A): A =
    IO.withTemporaryFile("credentials", ".properties") { file =>
      IO.write(file, content)
      val loaded = CredentialUtils.loadCredentialsWithOptions(file).toOption.get
      f(loaded)
    }

  private val base =
    "realm=Test Realm\nhost=repo.example.com\nuser=test-user\npassword=test-password\n"

  test("preemptive credentials default to false"):
    withCredentials(base) { loaded =>
      assert(!loaded.preemptive)
      assert(loaded.credentials.realm == "Test Realm")
      assert(loaded.credentials.host == "repo.example.com")
    }

  test("preemptive credentials parse true"):
    withCredentials(base + "preemptive=true\n") { loaded =>
      assert(loaded.preemptive)
    }

  test("invalid preemptive values are rejected"):
    IO.withTemporaryFile("credentials", ".properties") { file =>
      IO.write(file, base + "preemptive=maybe\n")
      assert(CredentialUtils.loadCredentialsWithOptions(file).isLeft)
      assert(CredentialUtils.loadCredentials(file).isRight)
    }
end CredentialUtilsSpec
