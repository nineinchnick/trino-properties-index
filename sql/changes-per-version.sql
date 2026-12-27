-- Given source and target versions, report every added, removed, and
-- deprecated property transition across adjacent indexed releases in
-- (SOURCE, TARGET], grouped by release version and status.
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
, version_pairs AS MATERIALIZED (
    SELECT version AS prev_version, next_version
    FROM (
        SELECT
            version
          , lead(version) OVER (ORDER BY version) AS next_version
        FROM (SELECT DISTINCT version FROM prop_versions)
    )
    WHERE prev_version >= ${SOURCE} AND next_version <= ${TARGET}
)
, groups AS (
    SELECT
        'new' AS status
      , cur.connector
      , cur.name
      , vp.next_version AS version
    FROM version_pairs vp
    JOIN prop_versions cur ON cur.version = vp.next_version
    LEFT JOIN prop_versions prev
      ON (prev.connector, prev.name, prev.version) = (cur.connector, cur.name, vp.prev_version)
    WHERE prev.name IS NULL
    UNION ALL
    SELECT
        'removed' AS status
      , prev.connector
      , prev.name
      , vp.next_version AS version
    FROM version_pairs vp
    JOIN prop_versions prev ON prev.version = vp.prev_version
    LEFT JOIN prop_versions cur
      ON (cur.connector, cur.name, cur.version) = (prev.connector, prev.name, vp.next_version)
    WHERE cur.name IS NULL
    UNION ALL
    SELECT
        'deprecated' AS status
      , cur.connector
      , cur.name
      , vp.next_version AS version
    FROM version_pairs vp
    JOIN prop_versions cur
      ON cur.version = vp.next_version
     AND cur.is_deprecated = 1
    LEFT JOIN prop_versions prev
      ON (prev.connector, prev.name, prev.version) = (cur.connector, cur.name, vp.prev_version)
    WHERE prev.name IS NULL OR prev.is_deprecated = 0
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
