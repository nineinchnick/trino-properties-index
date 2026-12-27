-- Given source and target versions, list properties from SOURCE that were
-- removed before TARGET and properties deprecated in TARGET, together with the
-- Trino release notes link for the version in which each change happened.
.import properties/properties.csv raw_properties --csv
WITH
prop_versions AS MATERIALIZED (
    SELECT
        plugin AS connector
      , config AS name
      , CAST(version AS INTEGER) AS version
      , max(CASE WHEN lower(is_deprecated) = 'true' THEN 1 ELSE 0 END) AS is_deprecated
    FROM raw_properties
    GROUP BY plugin, config, CAST(version AS INTEGER)
)
, versions AS MATERIALIZED (
    SELECT
        version
      , lead(version) OVER (ORDER BY version) AS next_version
    FROM (SELECT DISTINCT version FROM prop_versions)
)
, source_props AS MATERIALIZED (
    SELECT connector, name
    FROM prop_versions
    WHERE version = ${SOURCE}
)
, target_props AS MATERIALIZED (
    SELECT connector, name, is_deprecated
    FROM prop_versions
    WHERE version = ${TARGET}
)
, removed_candidates AS (
    SELECT s.connector, s.name
    FROM source_props s
    LEFT JOIN target_props t ON (t.connector, t.name) = (s.connector, s.name)
    WHERE t.name IS NULL
)
, removed_transitions AS (
    SELECT
        p.connector
      , p.name
      , min(v.next_version) AS version
    FROM removed_candidates r
    JOIN prop_versions p
      ON (p.connector, p.name) = (r.connector, r.name)
     AND p.version >= ${SOURCE}
     AND p.version < ${TARGET}
    JOIN versions v ON v.version = p.version
    LEFT JOIN prop_versions nxt
      ON (nxt.connector, nxt.name, nxt.version) = (p.connector, p.name, v.next_version)
    WHERE nxt.name IS NULL
    GROUP BY p.connector, p.name
)
, deprecated_targets AS MATERIALIZED (
    SELECT connector, name
    FROM target_props
    WHERE is_deprecated = 1
)
, last_not_deprecated AS (
    SELECT
        d.connector
      , d.name
      , coalesce(max(v.version), -1) AS cutoff_version
    FROM deprecated_targets d
    JOIN versions v ON v.version < ${TARGET}
    LEFT JOIN prop_versions p
      ON (p.connector, p.name, p.version) = (d.connector, d.name, v.version)
    WHERE p.name IS NULL OR p.is_deprecated = 0
    GROUP BY d.connector, d.name
)
, deprecated_since AS (
    SELECT
        d.connector
      , d.name
      , min(p.version) AS version
    FROM deprecated_targets d
    LEFT JOIN last_not_deprecated l ON (l.connector, l.name) = (d.connector, d.name)
    JOIN prop_versions p
      ON (p.connector, p.name) = (d.connector, d.name)
     AND p.is_deprecated = 1
     AND p.version <= ${TARGET}
     AND p.version > coalesce(l.cutoff_version, -1)
    GROUP BY d.connector, d.name
)
, groups AS (
    SELECT
        'removed' AS status
      , connector
      , name
      , version
    FROM removed_transitions
    UNION ALL
    SELECT
        CASE WHEN version > ${SOURCE} THEN 'deprecated' ELSE 'already-deprecated' END AS status
      , connector
      , name
      , version
    FROM deprecated_since
)
SELECT
    version
  , 'https://trino.io/docs/current/release/release-' || version || '.html' AS release_notes
  , status
  , group_concat(
        CASE WHEN connector = '' THEN name ELSE connector || ':' || name END,
        ', '
    ) AS names
FROM (
    SELECT DISTINCT version, status, connector, name
    FROM groups
    ORDER BY version, status, connector, name
)
GROUP BY version, status
ORDER BY version, status
;
