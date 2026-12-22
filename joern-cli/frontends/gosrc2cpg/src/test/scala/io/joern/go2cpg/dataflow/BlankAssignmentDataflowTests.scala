package io.joern.go2cpg.dataflow

import io.joern.dataflowengineoss.language.*
import io.joern.go2cpg.testfixtures.GoCodeToCpgSuite
import io.shiftleft.semanticcpg.language.*

class BlankAssignmentDataflowTests extends GoCodeToCpgSuite(withOssDataflow = true) {
  "Go assignments" should {
    val cpg = code("""
      |package main
      |import "net/http"
      |func handle(rw http.ResponseWriter, payload []byte) {
      |  var err error
      |  _, err = rw.Write(payload)
      |  notify(err)
      |}
      |func normal(rw http.ResponseWriter, payload []byte) {
      |  var count int
      |  var err error
      |  count, err = rw.Write(payload)
      |  notify(err)
      |}
      |func notify(err error) {}
      |""".stripMargin)

    "track the assigned error after a discarded value" in {
      val assignment = cpg.call.codeExact("_, err = rw.Write(payload)").head
      assignment.argument.l.map(arg => (arg.argumentIndex, arg.code)).sortBy(_._1) shouldBe
        List((1, "err"), (2, "rw.Write(payload)"))
      val lhs   = assignment.argument.isIdentifier.head
      val write = assignment.argument.isCall.head
      val sink  = cpg.method.nameExact("handle").call.nameExact("notify").argument(1)
      sink.reachableByFlows(write.argument(1)).exists { path =>
        path.elements.contains(lhs) && path.elements.contains(write)
      } shouldBe true
    }

    "preserve indices in a regular multi-assignment" in {
      val assignment = cpg.call.codeExact("count, err = rw.Write(payload)").head
      assignment.argument.l.map(arg => (arg.argumentIndex, arg.code)).sortBy(_._1) shouldBe
        List((1, "count"), (2, "err"), (3, "rw.Write(payload)"))
    }
  }
}
