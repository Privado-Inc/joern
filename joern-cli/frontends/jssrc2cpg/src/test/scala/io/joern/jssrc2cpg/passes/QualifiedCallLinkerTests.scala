package io.joern.jssrc2cpg.passes

import io.joern.jssrc2cpg.testfixtures.DataFlowCodeToCpgSuite
import io.joern.x2cpg.Defines.DynamicCallUnknownFullName
import io.shiftleft.semanticcpg.language.*

class QualifiedCallLinkerTests extends DataFlowCodeToCpgSuite {
  "Leave an unresolved qualified call alone when a local function shares its name" in {
    val cpg = code("""
      |function method() { return 'local'; }
      |function inspect(response) { return response.request().method(); }
      |method();
      |""".stripMargin)

    val List(qualified) = cpg.call.codeExact("response.request().method()").l
    val List(localCall) = cpg.call.codeExact("method()").l
    val List(local)     = cpg.method.nameExact("method").isExternal(false).l

    qualified.callee(using NoResolve).l shouldBe empty
    qualified.methodFullName shouldBe DynamicCallUnknownFullName
    localCall.callee(using NoResolve).fullName.l shouldBe List(local.fullName)
  }
}
