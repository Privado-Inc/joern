package io.joern.x2cpg

import io.joern.x2cpg.utils.OffsetUtils
import io.shiftleft.codepropertygraph.generated.DiffGraphBuilder
import io.shiftleft.codepropertygraph.generated.nodes.{NewIdentifier, NewLocal}
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class AstCreatorBaseTests extends AnyWordSpec with Matchers {
  private class Creator extends AstCreatorBase[Unit, Creator]("preflight")(ValidationMode.Disabled) {
    override def createAst(): DiffGraphBuilder                                = diffGraph
    override protected def line(node: Unit): Option[Int]                      = None
    override protected def column(node: Unit): Option[Int]                    = None
    override protected def lineEnd(node: Unit): Option[Int]                   = None
    override protected def columnEnd(node: Unit): Option[Int]                 = None
    override protected def code(node: Unit): String                           = ""
    override protected def offsetSource: Option[OffsetUtils.OffsetSourceType] = None
    override protected def unadjustedOffset(node: Unit): Option[(Int, Int)]   = None
  }

  "setArgumentIndices" should {
    "skip empty ASTs while preserving explicitly supplied positions" in {
      implicit val validation: ValidationMode = ValidationMode.Disabled
      val creator                             = new Creator
      val first                               = NewIdentifier().name("first")
      val second                              = NewIdentifier().name("second")
      val third                               = NewIdentifier().name("third")
      val realNonExpression                   = NewLocal().name("local")
      creator.setArgumentIndices(
        List(Ast(), Ast(first), Ast(), Ast(second), Ast(realNonExpression), Ast(third)),
        start = 4
      )
      List(first, second, third).map(_.argumentIndex) shouldBe List(4, 5, 7)
    }
  }
}
