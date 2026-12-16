import Issue9408.*

lazy val somePropSetting = settingKey[SomeProp]("something")
lazy val someInt = taskKey[Int]("some int")

somePropSetting := SomeProp(Some(scala.util.Random.nextInt(100)), None)
someInt := somePropSetting.value.v.get
