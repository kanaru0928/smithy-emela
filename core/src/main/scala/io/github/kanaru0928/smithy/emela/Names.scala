package io.github.kanaru0928.smithy.emela

import java.util.Locale
import software.amazon.smithy.model.shapes.ShapeType

private[emela] object Names:
  val standardModules = Set("Bytes", "Instant", "Map", "Dynamic")
  private val reserved = Set(
    "fn", "type", "enum", "error", "const", "trait", "impl", "effect", "handler",
    "layer", "import", "pub", "opaque", "suspend", "if", "else", "match", "where",
    "fail", "escape", "use", "with", "assert", "loop", "self", "as", "var", "return",
    "while", "let", "mut", "in", "do", "try", "catch", "throw", "async", "yield",
    "defer", "macro", "mod", "finally", "break", "continue", "for", "null", "nil",
    "typeof", "ensure", "instead"
  )
  private val modules = Set(
    "main", "lib", "prelude", "std", "int", "int64", "uint", "uint8", "uint64",
    "bool", "float", "string", "list", "option", "result", "self"
  )

  def snake(raw: String): String =
    raw.replaceAll("([A-Z])([A-Z][a-z])", "$1_$2")
      .replaceAll("([a-z])([A-Z])", "$1_$2")
      .split("_").filter(_.nonEmpty).mkString("_").toLowerCase(Locale.ROOT)

  def pascal(raw: String): String = snake(raw).split("_").map(_.capitalize).mkString

  def validType(s: String): Boolean =
    s.matches("[A-Z][a-zA-Z0-9]*") && s.exists(_.isLower) && s != "Self"

  def validModule(s: String): Boolean =
    s.matches("[a-z][a-z0-9]*(_[a-z][a-z0-9]*)*") && !modules(s) && validType(pascal(s))

  def typeName(raw: String): String =
    val s = pascal(raw)
    if s.headOption.exists(_.isDigit) then "Type" + s
    else if s.nonEmpty && !s.exists(_.isLower) then s + "Type"
    else s

  def value(raw: String): String =
    val s = snake(raw)
    if reserved(s) then s + "_value"
    else if s.headOption.exists(_.isDigit) then "value_" + s
    else s

private[emela] object CollisionAvoidance:
  private val reservedVariants = Set("None", "Some", "True", "False", "Less", "Equal", "Greater", "External", "Self")
  private val standard = Primitive.names.values.toSet ++ Set("List", "Map", "Option", "Never")

  private def fresh(base: String, used: Set[String]): String =
    if !used(base) then base
    else Iterator.from(2).map(i => base + i).find(n => !used(n)).get

  private def avoidPrelude(unit: CompilationUnit): CompilationUnit =
    val reserved = (standard -- Names.standardModules) ++ reservedVariants ++ Set("Ordering", "Capability")
    var used = unit.declarations.map(_.name).toSet
    val renamed = unit.types.map { t =>
      if !t.declared || !reserved(t.name) then t
      else
        val name = fresh(t.name + "Value", used)
        used += name
        t.copy(name = name)
    }
    unit.copy(types = renamed)

  def apply(input: CompilationUnit): CompilationUnit =
    val unit = if input.extension.flexibleNames then avoidPrelude(input) else input
    val problems = Diagnostics()
    def check(entries: Vector[(String, String)], upper: Boolean): Unit =
      entries.groupMap(_._2)(_._1).foreach { (name, ids) =>
        val valid = if upper then Names.validType(name) else name.matches("[a-z][a-z0-9_]*")
        if !valid || ids.size > 1 then
          problems.add(ids.sorted.mkString(", "), s"invalid or duplicate identifier '$name', rename it")
      }

    val declared = unit.declarations.map(t => t.id.toString -> t.name)
    check(declared, true)
    (declared :+ (unit.service.toString -> unit.effect)).foreach { (id, name) =>
      if standard(name) && !(unit.extension.flexibleNames && Names.standardModules(name)) then
        problems.add(id, s"$name is a standard type, rename it")
    }
    if !Names.validType(unit.effect) then problems.add(unit.service, "choose a valid effect name")
    check(unit.operations.map(o => o.id.toString -> o.name), false)
    val variantKinds = Set(ShapeType.ENUM, ShapeType.INT_ENUM, ShapeType.UNION)
    val constructors = unit.declarations.filterNot(t => variantKinds(t.kind)).map(_.name).toSet
    val types = unit.types.map { t =>
      val variants = variantKinds(t.kind)
      val members = t.fields.map(f => f.id.toString -> f.name)
      if !unit.extension.flexibleNames || !variants then check(members, variants)
      if !variants then t
      else
        var reserved = constructors ++ t.fields.map(_.name)
        val fields = t.fields.map { f =>
          val escape = unit.extension.flexibleNames && reservedVariants(f.name)
          if !escape && !constructors(f.name) then f
          else
            val name = fresh(if escape then f.name + "Value" else t.name + f.name, reserved)
            reserved += name
            f.copy(name = name)
        }
        if unit.extension.flexibleNames then check(fields.map(f => f.id.toString -> f.name), true)
        t.copy(fields = fields, unknown = fresh("Unknown", reserved))
    }
    problems.validate()
    unit.copy(types = types)
