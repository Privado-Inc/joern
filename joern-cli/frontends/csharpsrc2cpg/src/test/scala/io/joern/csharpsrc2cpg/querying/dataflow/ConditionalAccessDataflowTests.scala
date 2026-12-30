package io.joern.csharpsrc2cpg.querying.dataflow

import io.joern.csharpsrc2cpg.testfixtures.CSharpCode2CpgFixture
import io.joern.dataflowengineoss.language.*
import io.shiftleft.semanticcpg.language.*

class ConditionalAccessDataflowTests extends CSharpCode2CpgFixture(withDataFlow = true) {

  private def flowsToSend(argument: String) = {
    val cpg = code(basicBoilerplate(s"""
        |var email = "SECRET";
        |var x = $argument;
        |client.Send(x);
        |""".stripMargin))
    cpg.call.nameExact("Send").argument.reachableBy(cpg.literal.codeExact("\"SECRET\"")).l
  }

  "data" should {
    "flow through `?.`" in {
      flowsToSend("email?.Value") should not be empty
    }

    "flow through `?[`" in {
      flowsToSend("email?[0]") should not be empty
    }

    "flow into the arguments of a call after `?.` and an index" in {
      flowsToSend("clients?.All[0].Format(email)") should not be empty
    }
  }
}
