package io.joern.javasrc2cpg.querying.dataflow

import io.joern.dataflowengineoss.language.*
import io.joern.javasrc2cpg.testfixtures.JavaSrcCode2CpgFixture
import io.shiftleft.semanticcpg.language.*

class StringBuilderTests extends JavaSrcCode2CpgFixture(withOssDataflow = true) {

  private def flowsToSink(body: String, members: String = ""): Int = {
    val cpg = code(s"""
      |import java.util.List;
      |
      |class Foo {
      |  $members
      |  static void sink(Object o) {}
      |  void run(String secret, String other, boolean flag, Unknown unknown) {
      |    $body
      |  }
      |}
      |""".stripMargin)
    val source = cpg.method.nameExact("run").parameter.nameExact("secret")
    val sink   = cpg.call.nameExact("sink").argument
    sink.reachableBy(source).size
  }

  "data passed to a chained call on a string builder" should {
    "reach the builder" in {
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |sb.append("x").append(secret);
          |sink(sb.toString());""".stripMargin) should be > 0
    }

    "reach the builder from every position of the chain" in {
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |sb.append(secret).append("x").append("y");
          |sink(sb.toString());""".stripMargin) should be > 0
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |sb.append("x").append(secret).append("y");
          |sink(sb.toString());""".stripMargin) should be > 0
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |sb.append("x").append("y").insert(0, secret);
          |sink(sb.toString());""".stripMargin) should be > 0
    }

    "reach a StringBuffer" in {
      flowsToSink("""StringBuffer sb = new StringBuffer();
          |sb.append("x").append(secret);
          |sink(sb.toString());""".stripMargin) should be > 0
    }

    "reach the builder in a loop and through later calls" in {
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |for (String part : List.of(secret)) {
          |  if (flag) { sb.append("\n").append(part); }
          |}
          |sb.append("end");
          |String text = sb.toString();
          |sink(text);""".stripMargin) should be > 0
    }

    "reach a builder in a field" in {
      flowsToSink(
        """this.sb.append("x").append(secret);
          |sink(this.sb.toString());""".stripMargin,
        "private StringBuilder sb = new StringBuilder();"
      ) should be > 0
    }

    "reach the builder if a type in the chain is unknown" in {
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |sb.append(unknown.name()).append(secret);
          |sink(sb.toString());""".stripMargin) should be > 0
    }

    "reach the builder of the caller" in {
      flowsToSink(
        """StringBuilder sb = new StringBuilder();
          |fill(sb, secret);
          |sink(sb.toString());""".stripMargin,
        """static void fill(StringBuilder out, String value) { out.append("x").append(value); }"""
      ) should be > 0
    }

    "reach the return value of a method" in {
      flowsToSink(
        "sink(join(secret));",
        """static StringBuilder join(String value) {
          |  StringBuilder out = new StringBuilder();
          |  out.append("x").append(value);
          |  return out;
          |}""".stripMargin
      ) should be > 0
    }
  }

  "data passed to a chained call on a string builder" should {
    "not reach another builder" in {
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |StringBuilder clean = new StringBuilder();
          |sb.append("x").append(secret);
          |clean.append("x").append(other);
          |sink(clean.toString());""".stripMargin) shouldBe 0
    }

    "not reach a use before the call" in {
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |sink(sb.toString());
          |sb.append("x").append(secret);""".stripMargin) shouldBe 0
    }

    "not reach a new builder in the same variable" in {
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |sb.append("x").append(secret);
          |sb = new StringBuilder();
          |sink(sb.toString());""".stripMargin) shouldBe 0
    }

    "not reach the builder if the chain ends with another object" in {
      flowsToSink("""StringBuilder sb = new StringBuilder();
          |sb.append("x").toString().concat(secret);
          |sink(sb.toString());""".stripMargin) shouldBe 0
    }
  }
}
