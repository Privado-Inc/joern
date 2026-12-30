package io.joern.x2cpg.frontendspecific

import java.util.regex.Pattern
import scala.util.matching.Regex

package object javasrc2cpg {

  object ParameterNames {
    val EnableTypeRecovery = "enable-type-recovery"
  }

  /** Regexes matching common JVM build-tool / IDE / VCS folder names. Used to prune tree traversal so we don't descend
    * into caches, generated output, repo metadata, or test roots.
    */
  val JvmDefaultIgnoredFolders: List[Regex] =
    ignoredFolderPatterns(List(".git", ".mvn", ".gradle", "build", "target", "out", "node_modules", ".idea", "test"))

  /** Folders to skip when reading Java sources. Names of build output folders such as `build`, `target` and `out` are
    * missing on purpose, because they are also valid package names.
    */
  val JavaSourceIgnoredFolders: List[Regex] =
    ignoredFolderPatterns(List(".git", ".mvn", "test"))

  private def ignoredFolderPatterns(names: List[String]): List[Regex] =
    names
      .map(Pattern.quote)
      .flatMap { name =>
        List(s"(^|\\\\)$name($$|\\\\)".r.unanchored, s"(^|/)$name($$|/)".r.unanchored)
      }
}
