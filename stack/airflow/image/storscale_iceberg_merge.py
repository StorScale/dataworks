"""dlt's merge into an Iceberg table, made to take a batch without every column.

dlt adds a column to its schema only once a value comes for it, so in a load
where a column first has a value partway through (a field a source had kept
empty), the load's files written before it lack the column. dlt's merge
(dlt.common.libs.pyiceberg.merge_iceberg_table, 1.30.0) evolves the table to
the file's columns and then upserts with pyiceberg, which casts the file to the
table's schema by name and position, and refuses one that lacks a column: "Target
schema's field names are not matching the table's field names". The load then
fails on every run, retrying the same package, and nothing newer is loaded.

Which way it fails depends on the order dlt loads the package's files in: the
file without the column after the one with it (the table's rows have it, the
file not), or the other way (the file has it, the table's rows, read at the last
snapshot, not). apply() handles both:

  - dlt's merge: once the table (read afresh, since dlt loads a package's files
    at once) has the file's columns, the file gets the table's, in its order, a
    column it lacks as nulls (what dlt would have written for those rows);
  - pyiceberg's comparison of the file with the table's matching rows: each
    gets the other's missing columns as nulls.

A file can also hold a key twice: an API paged by when a row last changed
gives a row again on a later page, changed during the copy or, with a cursor
coarser than its timestamps, unchanged (Dev's CRM, 2026-12-07: a millisecond
cursor over microsecond updatedAt repeats rows at page ends on every run).
pyiceberg refuses that ("Duplicate rows found in source dataset based on the
key columns"), and the package is retried on every run as above, so the file
keeps each key's last row (the later page, the newer copy).
"""
import pyarrow as pa
import pyarrow.compute as pc
from dlt.common.libs import pyiceberg as dlt_pyiceberg
from dlt.common.schema.utils import get_columns_names_with_prop, get_first_column_name_with_prop


def conform(table, data: pa.Table) -> pa.Table:
    """data with the Iceberg table's columns, in its order: those it lacks as nulls. The table is read
    afresh first: dlt loads a package's files at once, and another of them may have just added a column."""
    table.refresh()
    with table.update_schema() as update:   # as dlt's merge does first: the file's new columns in the table
        update.union_by_name(dlt_pyiceberg.ensure_iceberg_compatible_arrow_schema(data.schema))
    wanted = table.schema().as_arrow()
    if wanted.names == data.column_names:
        return data
    arrays, fields = [], []
    for f in wanted:
        if f.name in data.column_names:
            arrays.append(data.column(f.name))
            fields.append(data.schema.field(f.name))
        else:
            arrays.append(pa.nulls(data.num_rows, f.type))
            fields.append(pa.field(f.name, f.type, nullable=True))
    return pa.Table.from_arrays(arrays, schema=pa.schema(fields))


def join_columns(schema) -> list:
    """The columns dlt's merge upserts on (as merge_iceberg_table picks them)."""
    if "parent" in schema:
        return [get_first_column_name_with_prop(schema, "unique")]
    return get_columns_names_with_prop(schema, "primary_key")


def last_per_key(data: pa.Table, keys: list) -> pa.Table:
    """data with each key's last row only, in the order those rows came."""
    keys = [k for k in keys if k and k in data.column_names]
    if not keys or data.num_rows < 2:
        return data
    row = "__storscale_row"
    last = (data.select(keys).append_column(row, pa.array(range(data.num_rows), pa.int64()))
            .group_by(keys, use_threads=False).aggregate([(row, "max")])[f"{row}_max"])
    if len(last) == data.num_rows:
        return data
    return data.take(pc.take(last, pc.sort_indices(last)))


def aligned(source: pa.Table, target: pa.Table):
    """pyiceberg's upsert compares the file (source) with the table's matching rows (target), which it
    reads at the table's last snapshot: before a column the file just added, or with one the file
    lacks. Each gets the other's missing columns as nulls, the target in the source's order."""
    for name in target.column_names:
        if name not in source.column_names:
            source = source.append_column(target.schema.field(name).with_nullable(True), pa.nulls(source.num_rows, target.schema.field(name).type))
    for name in source.column_names:
        if name not in target.column_names:
            target = target.append_column(source.schema.field(name).with_nullable(True), pa.nulls(target.num_rows, source.schema.field(name).type))
    return source, target.select(source.column_names)


def apply():
    """Have dlt's filesystem destination merge through conform (it imports the function as it loads a job)."""
    merge = dlt_pyiceberg.merge_iceberg_table
    if getattr(merge, "storscale_conformed", False):
        return

    def conformed(table, data, schema, load_table_name):
        return merge(table, conform(table, last_per_key(data, join_columns(schema))), schema, load_table_name)

    conformed.storscale_conformed = True
    dlt_pyiceberg.merge_iceberg_table = conformed

    from pyiceberg.table import upsert_util
    rows_to_update = upsert_util.get_rows_to_update

    def rows_to_update_aligned(source_table, target_table, join_cols):
        return rows_to_update(*aligned(source_table, target_table), join_cols)

    upsert_util.get_rows_to_update = rows_to_update_aligned
