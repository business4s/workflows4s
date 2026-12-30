package workflows4s.skunk.postgres

import skunk.data.Identifier

/** Renders a relation name so that it can be embedded into SQL as a literal (`sql"... from #$relationName ..."`).
  *
  * A [[skunk.data.Identifier]] covers a single relation name, so a schema-qualified name such as `reporting.workflow_journal` cannot be handed to it
  * as a whole: `Identifier#sql` would quote the complete string (`"reporting.workflow_journal"`), and Postgres would then look for one relation whose
  * *name* contains a dot instead of resolving `workflow_journal` in schema `reporting`. Splitting the name and rendering every part separately
  * supports both `table` and `schema.table`, and still rejects or quotes everything that is not a plain name.
  */
private[postgres] object RelationName {

  def render(relationName: String): String =
    relationName.split("""\.""", -1) match {
      case Array(table)         => renderPart(table)
      case Array(schema, table) => s"${renderPart(schema)}.${renderPart(table)}"
      case parts                => throw new IllegalArgumentException(s"Illegal relation name: '${parts.mkString(".")}'")
    }

  private def renderPart(name: String): String =
    Identifier
      .fromValue(name)
      .fold(err => throw new IllegalArgumentException(err.toString), identity)
      .sql
}
