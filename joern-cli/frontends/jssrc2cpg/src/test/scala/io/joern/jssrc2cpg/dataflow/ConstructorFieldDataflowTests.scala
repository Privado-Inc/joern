package io.joern.jssrc2cpg.dataflow

import io.joern.dataflowengineoss.language.*
import io.joern.jssrc2cpg.testfixtures.DataFlowCodeToCpgSuite
import io.shiftleft.semanticcpg.language.*

class ConstructorFieldDataflowTests extends DataFlowCodeToCpgSuite {

  "Flow from literals in a concatenated constructor field initializer" in {
    val cpg = code("""
      |function send(url) { post(url); }
      |function choosePath(ignored, path) { return path; }
      |class HealthCheck {
      |  constructor() {
      |    this.east = 'https://east.example.com' + '/v1' + '/health';
      |    this.west = 'https://west.example.com/health';
      |    this.localPath = choosePath('https://unused.example.com', '/health');
      |  }
      |  check() {
      |    send(this.east);
      |    send(this.west);
      |    send(this.localPath);
      |  }
      |}
      |""".stripMargin)

    val source = cpg.literal.code(".*example\\.com.*").l
    val sink   = cpg.call.nameExact("post").argument(1).l
    source.size shouldBe 3
    sink.size shouldBe 1
    sink.reachableBy(source).code.toSet shouldBe source.codeNot(".*unused.*").code.toSet
  }

  "Keep concatenated field initializers on another receiver separate from this instance" in {
    val cpg = code("""
      |class Checker {
      |  constructor(other) {
      |    other.endpoint = 'https://wrong.example.org' + '/logs';
      |    this.endpoint = '/local/audiences';
      |  }
      |  check() { post(this.endpoint); }
      |}
      |""".stripMargin)

    val sink         = cpg.call.nameExact("post").argument(1).l
    val localUrl     = cpg.literal.code(".*/local/audiences.*").l
    val unrelatedUrl = cpg.literal.code(".*wrong\\.example\\.org.*").l
    sink.size shouldBe 1
    unrelatedUrl.size shouldBe 1
    sink.reachableBy(localUrl).l should not be empty
    sink.reachableBy(unrelatedUrl).l shouldBe empty
  }
}
