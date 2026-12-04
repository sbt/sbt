package example

object PassTest extends verify.BasicTestSuite:
  test("pass"):
    assert(new Svc().v >= 0)

object FailTest extends verify.BasicTestSuite:
  test("fail"):
    assert(new Svc().v < 0)
