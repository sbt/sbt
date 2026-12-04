package example

class Svc:
  def v: Int = new Svc.Impl().v

object Svc:
  class Impl:
    def v: Int = Dep.value
