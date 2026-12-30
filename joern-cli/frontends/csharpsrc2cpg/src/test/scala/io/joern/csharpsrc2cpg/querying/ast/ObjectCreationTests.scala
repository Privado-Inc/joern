package io.joern.csharpsrc2cpg.querying.ast

import io.joern.csharpsrc2cpg.testfixtures.CSharpCode2CpgFixture
import io.joern.x2cpg.Defines
import io.shiftleft.codepropertygraph.generated.Operators
import io.shiftleft.codepropertygraph.generated.nodes.{Block, Call, Identifier}
import io.shiftleft.semanticcpg.language.*

class ObjectCreationTests extends CSharpCode2CpgFixture {

  "assignment to an object creation for a known class" should {
    val cpg = code("""
        |using System.Text;
        |var x = new StringBuilder();
        |""".stripMargin)

    "have correct constructor call properties" in {
      inside(cpg.call.nameExact(Defines.ConstructorMethodName).headOption) { case Some(ctor) =>
        ctor.typeFullName shouldBe "System.Text.StringBuilder"
        ctor.methodFullName shouldBe "System.Text.StringBuilder.<init>"
      }
    }

    "have correct typeFullName for the assigned variable" in {
      cpg.assignment.target.isIdentifier.nameExact("x").typeFullName.l shouldBe List("System.Text.StringBuilder")
    }
  }

  "assignment to a fully-qualified object creation for a known class" should {
    val cpg = code("""
        |var x = new System.Text.StringBuilder();
        |""".stripMargin)

    "have correct constructor call properties" in {
      inside(cpg.call.nameExact(Defines.ConstructorMethodName).headOption) { case Some(ctor) =>
        ctor.typeFullName shouldBe "System.Text.StringBuilder"
        ctor.methodFullName shouldBe "System.Text.StringBuilder.<init>"
      }
    }

    "have correct typeFullName for the assigned variable" in {
      cpg.assignment.target.isIdentifier.nameExact("x").typeFullName.l shouldBe List("System.Text.StringBuilder")
    }
  }

  "an object creation with an initializer" should {
    val cpg = code("""
        |using System.Text;
        |var x = new StringBuilder(5) { Capacity = 10 };
        |var y = new StringBuilder() { };
        |""".stripMargin)

    "be lowered to a block that sets the members of a temporary object" in {
      inside(cpg.assignment.where(_.target.isIdentifier.nameExact("x")).source.l) { case (block: Block) :: Nil =>
        block.typeFullName shouldBe "System.Text.StringBuilder"
        block.local.name.l shouldBe List("<tmp>0")
        inside(block.astChildren.isExpression.l) {
          case (creation: Call) :: (member: Call) :: (result: Identifier) :: Nil =>
            creation.name shouldBe Operators.assignment
            creation.argument(1).code shouldBe "<tmp>0"
            inside(creation.argument(2)) { case ctor: Call =>
              ctor.methodFullName shouldBe "System.Text.StringBuilder.<init>"
              ctor.argument.code.l shouldBe List("this", "5")
            }

            member.name shouldBe Operators.assignment
            member.code shouldBe "Capacity = 10"
            inside(member.argument(1)) { case target: Call =>
              target.name shouldBe Operators.fieldAccess
              target.code shouldBe "<tmp>0.Capacity"
              target.argument.isIdentifier.name.l shouldBe List("<tmp>0")
              target.argument.isFieldIdentifier.canonicalName.l shouldBe List("Capacity")
            }

            result.name shouldBe "<tmp>0"
            result.refsTo.l shouldBe block.local.l
        }
      }
    }

    "keep the type of the assigned variable" in {
      cpg.assignment.target.isIdentifier.nameExact("x").typeFullName.l shouldBe List("System.Text.StringBuilder")
    }

    "stay a call if the initializer is empty" in {
      inside(cpg.assignment.where(_.target.isIdentifier.nameExact("y")).source.l) { case (ctor: Call) :: Nil =>
        ctor.name shouldBe Defines.ConstructorMethodName
      }
    }
  }

  "a member of the result of a generic call" should {
    val cpg = code("""
        |public class Person { public string Email { get; set; } }
        |public class Loader
        |{
        |  public T Get<T>(int id) { return default(T); }
        |  public void InInitializer(int id) { var a = new Person { Email = Get<Person>(id).Email }; }
        |  public void InStatement(int id) { var b = Get<Person>(id).Email; }
        |}
        |""".stripMargin)

    "be a member access on the call" in {
      List("InInitializer", "InStatement").foreach { method =>
        cpg.method.nameExact(method).ast.isCall.nameExact("Get").code.l shouldBe List("Get<Person>(id)")
        cpg.method.nameExact(method).ast.isCall.code("Get<Person>[(]id[)][.]Email").size shouldBe 1
      }
    }
  }

  "a member of an expression that has no AST" should {
    val cpg = code("""
        |public class Loader
        |{
        |  public void Run(System.Func<int, System.Func<int, string>> f) { var a = f(1)(2).Length; }
        |  public void Other() { }
        |}
        |""".stripMargin)

    "not remove the file" in {
      cpg.method.name("Run|Other").name.toSet shouldBe Set("Run", "Other")
    }
  }
}
