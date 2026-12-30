package io.joern.csharpsrc2cpg.datastructures

import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class CSharpScopeTests extends AnyWordSpec with Matchers {

  "tryAndRestore" should {
    "remove the scopes that a failure leaves behind" in {
      val scope = new CSharpScope(CSharpProgramSummary())
      scope.pushNewScope(MethodScope("Foo.A"))

      val result = scope.tryAndRestore {
        scope.pushNewScope(MethodScope("Foo.A.<lambda>0"))
        scope.pushNewScope(BlockScope)
        throw new NoSuchElementException("key not found")
      }

      result.isFailure shouldBe true
      scope.size shouldBe 1
      scope.surroundingScopeFullName shouldBe Some("Foo.A")
    }

    "return the result of a body that succeeds" in {
      val scope = new CSharpScope(CSharpProgramSummary())
      scope.tryAndRestore(1).toOption shouldBe Some(1)
    }
  }
}
