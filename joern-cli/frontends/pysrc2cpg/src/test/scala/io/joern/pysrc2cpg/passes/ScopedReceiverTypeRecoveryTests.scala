package io.joern.pysrc2cpg.passes

import io.joern.pysrc2cpg.testfixtures.PySrc2CpgFixture
import io.joern.x2cpg.frontendspecific.pysrc2cpg.PythonPostProcessing
import io.joern.x2cpg.passes.frontend.XTypeRecoveryConfig
import io.shiftleft.semanticcpg.language.*
import io.shiftleft.semanticcpg.layers.LayerCreatorContext

class ScopedReceiverTypeRecoveryTests extends PySrc2CpgFixture(withOssDataflow = false, withPostProcessing = false) {
  "Python receiver recovery" should {
    lazy val cpg = {
      val graph = code("""
      |import urllib.request as web
      |import requests as http
      |import httpx
      |
      |class LocalClient:
      |    def get(self, url):
      |        return url
      |
      |class Service:
      |    def __init__(self):
      |        self.client = httpx.Client()
      |
      |    def run(self, url):
      |        return self.client.get(url)
      |
      |def imported(url):
      |    web.urlopen(url)
      |    return http.get(url)
      |
      |def shadowed(web, http, url):
      |    web.urlopen(url)
      |    return http.get(url)
      |
      |def typed(http: LocalClient, url):
      |    return http.get(url)
      |
      |def rebound(url, replacement):
      |    import requests as http
      |    http.get(url)
      |    http = replacement
      |    return http.get(url)
      |
      |def rebound_client(url):
      |    import requests as http
      |    http = LocalClient()
      |    return http.get(url)
      |""".stripMargin).cpg
      new PythonPostProcessing(XTypeRecoveryConfig()).run(new LayerCreatorContext(graph))
      graph
    }

    "retain the module identity on the imported binding" in {
      val calls = cpg.method.nameExact("imported").ast.isCall
      calls.nameExact("urlopen").methodFullName.l shouldBe List("urllib.py:<module>.request.urlopen")
      cpg.method.nameExact("imported").ast.isCall.nameExact("get").methodFullName.l shouldBe
        List("requests.py:<module>.get")
    }

    "keep the module identity off same-named parameters" in {
      val calls = cpg.method.nameExact("shadowed").ast.isCall.nameExact("urlopen", "get").l
      calls.size shouldBe 2
      all(calls.map(_.methodFullName)) shouldBe "<unknownFullName>"
      calls.flatMap(_.dynamicTypeHintFullName) shouldBe empty
      calls.flatMap(_.callee.fullName) shouldBe empty
    }

    "preserve a concrete type supplied by a shadowing parameter" in {
      inside(cpg.method.nameExact("typed").ast.isCall.nameExact("get").methodFullName.l) { case List(fullName) =>
        fullName should endWith("LocalClient.get")
      }
    }

    "resolve the import before rebinding and discard its type after rebinding" in {
      val calls = cpg.method.nameExact("rebound").ast.isCall.nameExact("get").l.sortBy(_.lineNumber)
      calls.map(_.methodFullName) shouldBe List("requests.py:<module>.get", "<unknownFullName>")
      calls.last.dynamicTypeHintFullName shouldBe empty
    }

    "use the replacement type after rebinding an imported name" in {
      inside(cpg.method.nameExact("rebound_client").ast.isCall.nameExact("get").methodFullName.l) {
        case List(fullName) => fullName should endWith("LocalClient.get")
      }
    }

    "resolve an instance receiver using its member's constructor" in {
      cpg.method.nameExact("run").ast.isCall.nameExact("get").methodFullName.l shouldBe
        List("httpx.py:<module>.Client.<returnValue>.get")
    }
  }
}
