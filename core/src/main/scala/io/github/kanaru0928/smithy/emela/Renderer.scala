package io.github.kanaru0928.smithy.emela

import software.amazon.smithy.build.SmithyBuildException
import software.amazon.smithy.model.shapes.{ShapeId, ShapeType}

private[emela] object Renderer:
  def apply(unit: CompilationUnit): Vector[(String, String)] =
    val renderer = RendererImpl(unit)
    // Detect unrepresentable recursive collections before descending into their codecs.
    val types = renderer.typeSource
    unit.pomeManifest match
      case Some(manifest) => Vector(
        "Pome.toml" -> manifest,
        "src/lib.emel" -> renderer.serviceSource,
        "src/types.emel" -> types
      )
      case None => Vector(
        s"${unit.module}.emel" -> renderer.serviceSource,
        s"${unit.module}_types.emel" -> types
      ).sortBy(_._1)

private final class RendererImpl(unit: CompilationUnit):
  import ShapeType.*
  private val imports = scala.collection.mutable.SortedSet.empty[String]
  private lazy val qualifiedImports = unit.declarations.iterator.flatMap { t =>
    Iterator.single(t.name) ++ t.fields.iterator.map(_.name)
  }.filter(Names.standardModules).toSet

  private def standard(name: String): String =
    if !Names.standardModules(name) then name
    else if unit.extension.flexibleNames && qualifiedImports(name) then
      imports += s"import Std.$name"
      s"$name.$name"
    else
      imports += s"import Std.$name.{$name}"
      name

  private def fieldType(f: Field, path: Set[ShapeId] = Set.empty): String =
    val t = typeName(f.target, path)
    if f.optional then s"Option[$t]" else t

  private def typeName(id: ShapeId, path: Set[ShapeId]): String =
    if id == Primitive.unit then return "()"
    if path(id) then throw SmithyBuildException(s"$id: recursive collection, introduce a structure")
    val t = unit.byId(id)
    t.kind match
      case LIST => s"List[${fieldType(t.fields.head, path + id)}]"
      case MAP =>
        val value = t.fields.find(_.id.getMember.get == "value").get
        s"${standard("Map")}[String, ${fieldType(value, path + id)}]"
      case _ if t.declared => t.name
      case _ => standard(Primitive.names(t.kind))

  private def declaration(t: DataType): String = t.kind match
    case STRUCTURE =>
      val keyword = if t.error then "error" else "type"
      val args = t.fields.map(f => s"${f.name}: ${fieldType(f)}")
      val suffix = if t.error && args.isEmpty then "" else args.mkString("(", ", ", ")")
      s"pub $keyword ${t.name}$suffix"
    case UNION | ENUM | INT_ENUM =>
      val variants = t.fields.map { f =>
        if t.kind == UNION && f.target != Primitive.unit then s"${f.name}(${fieldType(f)})"
        else f.name
      }
      val unknown = t.kind match
        case UNION => "String, " + standard("Dynamic")
        case INT_ENUM => "Int"
        case _ => "String"
      (variants :+ s"${t.unknown}($unknown)").mkString(s"pub enum ${t.name} {\n  ", "\n  ", "\n}")
    case _ => s"pub type ${t.name}(value: ${standard(Primitive.names(t.kind))})"

  def typeSource: String =
    val types = unit.declarations.map(declaration)
    (imports.toVector ++ types).mkString("\n") + "\n"

  def serviceSource: String =
    val http = unit.protocol.isDefined
    val runtime = if unit.effect == "ClientError" then "SmithyEmelaRuntime.ClientError" else "ClientError"
    val runtimeImport = if runtime == "ClientError" then "import SmithyEmelaRuntime.{ClientError}"
      else "import SmithyEmelaRuntime"
    val local = Set(unit.effect, unit.client, unit.config, "ClientError", "InvalidWire", "XmlField", "XmlShape")
    val names =
      if http then unit.declarations.map(_.name)
      else unit.operations.flatMap(_.references).filterNot(_ == Primitive.unit).map(unit.byId(_).name)
    def qualify(name: String): Boolean = unit.extension.flexibleNames || local(name)
    val (qualified, direct) = names.distinct.sorted.partition(qualify)
    def ref(name: String) = if qualify(name) then s"${unit.typeModule}.$name" else name
    val httpClient = Option.when(http)(unit.extension.httpClient(unit, ref, runtime))
    val dependencies = httpClient.toVector.flatMap(_.imports)
    val lines = dependencies ++ Vector(runtimeImport) ++
      Option.when(qualified.nonEmpty && direct.isEmpty)(s"import ${unit.typeModule}") ++
      Option.when(direct.nonEmpty)(s"import ${unit.typeModule}.{${direct.mkString(", ")}}")
    def data(id: ShapeId) = ref(unit.byId(id).name)
    val methods = unit.operations.map { op =>
      val args = if op.input == Primitive.unit then "" else s"input: ${data(op.input)}"
      val result = if op.output == Primitive.unit then "()" else data(op.output)
      val errors = op.errors.map(data) :+ runtime
      s"  suspend fn ${op.name}($args) -> $result\n    fails ${errors.mkString(" | ")}"
    }
    val client = httpClient.fold("")(_.render)
    s"${lines.mkString("\n")}\n\npub effect ${unit.effect} {\n${methods.mkString("\n")}\n}\n$client"
