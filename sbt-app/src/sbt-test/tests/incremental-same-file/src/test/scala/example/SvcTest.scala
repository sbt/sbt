package example

object SvcTest extends verify.BasicTestSuite:
  test("v"):
    assert(new Svc().v == 1)
