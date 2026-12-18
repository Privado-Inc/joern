package io.joern.x2cpg.passes.callgraph

import io.joern.x2cpg.Defines.DynamicCallUnknownFullName
import io.shiftleft.codepropertygraph.generated.{Cpg, EdgeTypes}
import io.shiftleft.codepropertygraph.generated.nodes.{NewCall, NewMethod}
import io.shiftleft.semanticcpg.language.*
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

import scala.util.Using

class NaiveCallLinkerTests extends AnyWordSpec with Matchers {
  "Name-only linking with external methods disabled" should {
    "leave an unrelated external method unlinked and preserve existing and internal links" in {
      Using.resource(Cpg.empty) { cpg =>
        val graph        = Cpg.newDiffGraphBuilder
        val external     = NewMethod().name("method").fullName("package:method").isExternal(true)
        val internal     = NewMethod().name("local").fullName("example.js::program:local").isExternal(false)
        val unresolved   = NewCall().name("method").code("response.request().method()")
        val knownCall    = NewCall().name("method").code("client.method()").methodFullName(external.fullName)
        val internalCall = NewCall().name("local").code("local()")
        val externalLocal = NewMethod().name("local").fullName("package:local").isExternal(true)
        internalCall.methodFullName(DynamicCallUnknownFullName)

        Seq(external, internal, externalLocal, unresolved, knownCall, internalCall).foreach(graph.addNode)
        graph.addEdge(knownCall, external, EdgeTypes.CALL)
        flatgraph.DiffGraphApplier.applyDiff(cpg.graph, graph)

        new NaiveCallLinker(cpg, allowUnverifiedReceivers = false).createAndApply()

        cpg.call.codeExact(unresolved.code).callee(using NoResolve).l shouldBe empty
        cpg.call.codeExact(knownCall.code).callee(using NoResolve).fullName.l shouldBe List(external.fullName)
        cpg.call.codeExact(internalCall.code).callee(using NoResolve).fullName.l shouldBe List(internal.fullName)
        cpg.call.codeExact(internalCall.code).methodFullName.l shouldBe List(DynamicCallUnknownFullName)
      }
    }
  }
}
