/*
 * sbt
 * Copyright 2023, Scala center
 * Copyright 2011 - 2022, Lightbend, Inc.
 * Copyright 2008 - 2010, Mark Harrah
 * Licensed under Apache License 2.0 (see LICENSE)
 */

package sbt.internal.sona

import gigahorse.Request
import verify.BasicTestSuite

import java.util.Base64

object SonaUserAgentTest extends BasicTestSuite:

  test("the OAuth client sends the given User-Agent and the credentials"):
    val userAgent = "sbt/2.1 (+https://www.scala-sbt.org/)"
    val transform = SonaClient.oauthTransform("user", "token", userAgent)
    val headers = transform(Request(s"${SonaClient.baseUrl}/publisher/status")).headers
    val credentials = Base64.getEncoder.encodeToString("user:token".getBytes("UTF-8"))
    val expectedAuth = "Bearer " + credentials
    assert(headers.get("User-Agent").map(_.mkString).contains(userAgent))
    assert(headers.get("Authorization").map(_.mkString).contains(expectedAuth))
end SonaUserAgentTest
