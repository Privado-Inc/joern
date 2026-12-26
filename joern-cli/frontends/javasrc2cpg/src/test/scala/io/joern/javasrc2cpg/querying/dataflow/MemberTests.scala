package io.joern.javasrc2cpg.querying.dataflow

import io.joern.javasrc2cpg.testfixtures.{JavaDataflowFixture, JavaSrcCode2CpgFixture}
import io.joern.dataflowengineoss.language.*
import io.shiftleft.semanticcpg.language.*

class MemberTests extends JavaDataflowFixture {

  behavior of "Dataflow from non-static members"

  override val code: String =
    """
      | class Foo {
      |
      |   int x = "abc";
      |
      |   public void foo() {
      |     sink(x);
      |   }
      | }
      |""".stripMargin

  it should "find flow from member to sink" in {
    val sink   = cpg.call("sink").argument(1).l
    val source = cpg.member.name("x").l
    sink.size shouldBe 1
    source.size shouldBe 1
    sink.reachableBy(source).size shouldBe 1
  }

  it should "find flow from literal to sink" in {
    val sink   = cpg.call("sink").argument(1).l
    val source = cpg.literal.code("\"abc\"").l
    sink.size shouldBe 1
    source.size shouldBe 1
    sink.reachableBy(source).size shouldBe 1
  }

}

class MoreMemberTests extends JavaDataflowFixture {

  behavior of "Dataflow from uninitialized members"

  override val code = """
                            |public class Foo {
                            |  private static final String trackMe;
                            |  public void m() {
                            |     sink(trackMe);
                            |  }
                            |}
                            |""".stripMargin

  it should "find flow from member to sink" in {
    val src = cpg.member.name("trackMe").l
    val snk = cpg.call("sink").argument(1).l
    src.size shouldBe 1
    snk.size shouldBe 1
    snk.reachableBy(src).size shouldBe 1
  }

}

class MemberFromFactoryCallTests extends JavaDataflowFixture {

  behavior of "Dataflow from an argument of the call that initializes a member"

  override val code: String =
    """
      |class Quotes {
      |  private QuoteApi api;
      |  private QuoteApi other;
      |
      |  @PostConstruct
      |  public void setUp() {
      |    this.api = factory.supplyClient(QuoteApi.class, "https://api.example.com/");
      |    this.other = factory.supplyClient(QuoteApi.class, "https://other.example.com/");
      |  }
      |
      |  public void quote() {
      |    sink(api);
      |  }
      |}
      |""".stripMargin

  it should "find flow from the literal to a use of the member in another method" in {
    val sink = cpg.call("sink").argument(1).l
    sink.size shouldBe 1
    sink.reachableBy(cpg.literal.code("\"https://api.example.com/\"")).size shouldBe 1
    sink.reachableBy(cpg.literal.code("\"https://other.example.com/\"")).size shouldBe 0
  }
}
