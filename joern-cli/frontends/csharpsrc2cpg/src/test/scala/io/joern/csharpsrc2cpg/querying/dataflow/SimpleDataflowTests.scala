package io.joern.csharpsrc2cpg.querying.dataflow

import io.joern.csharpsrc2cpg.testfixtures.CSharpCode2CpgFixture
import io.shiftleft.semanticcpg.language.*
import io.joern.dataflowengineoss.language.*

class SimpleDataflowTests extends CSharpCode2CpgFixture(withDataFlow = true) {

  "a source with a simple re-assignment" should {

    val cpg = code(basicBoilerplate("""
        |int i = 0;
        |int a = i + 1;
        |Console.WriteLine(a);
        |""".stripMargin))

    "still propagate to the sink" in {
      val src  = cpg.assignment.target.isIdentifier.nameExact("i").l
      val sink = cpg.call.nameExact("WriteLine").l
      sink.reachableBy(src).size shouldBe 1
    }

  }

  "an element read with several indexes" should {
    val cpg = code(basicBoilerplate("""
        |var grid = LoadGrid();
        |var name = grid[0, 1];
        |Console.WriteLine(name);
        |""".stripMargin))

    "find a path from the array to the use of the element" in {
      val src  = cpg.call.nameExact("LoadGrid").l
      val sink = cpg.call.nameExact("WriteLine").argument.l
      sink.reachableBy(src).size shouldBe 1
    }
  }

}
