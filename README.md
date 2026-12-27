# trino-properties-index

An index of all available properties in different releases of Trino.

## Usage

### Web UI

No Java or local build is required to browse property changes. Open the hosted
GitHub Pages site at https://nineinchnick.github.io/trino-properties-index/ or
serve the repository locally over HTTP (for example `python3 -m http.server` in
the repository root and open `http://localhost:8000/`). Pick a source version
lower than the target version to load only the per-version CSV files in that
range, filter by status (`removed`, `deprecated`, `added`), connector, or search
text, and jump directly to the matching Trino release notes.

### Local CLI and scanner build

Install correct Java version (see `.java-version`) and make sure the `JAVA_HOME` 
environmental variable is set correctly.

Run `./mvnw package` to build the project. 

### Search the property index

The report script requires [sqlite3](https://www.sqlite.org/) and `envsubst`
(from GNU `gettext`). It loads the Trino properties index stored locally in the
[properties](properties) folder into an in-memory SQLite database and queries
property changes between any two indexed Trino releases.

Run `./report.sh -s 455 -t 457` to list properties from the source release that
were removed before the target release, as well as properties deprecated in the
target release (`deprecated` when deprecated during the upgrade range, or
`already-deprecated` when deprecated at or before the source release), together
with links to the corresponding Trino release notes. Pass `-a`
(`./report.sh -a -s 455 -t 457`) to list all added, removed, and deprecated
property transitions across the range.

Example output (excerpt):
```bash
Removed and deprecated properties:
      version = 440
release_notes = https://trino.io/docs/current/release/release-440.html
       status = already-deprecated
        names = deprecated.regex-library

      version = 457
release_notes = https://trino.io/docs/current/release/release-457.html
       status = removed
        names = failure-injection.expiration-period, failure-injection.request-timeout
```

### Update the property index 

In case that the local properties index of the project does not include the properties 
corresponding to a particular Trino release, run `properties/update.sh` to retrieve and
save locally those properties.

This operation may require retrieving several versions of the 
`io.trino:trino-server:${version}:tar.gz` artifacts to the local Maven repository of the
machine on which the tool is being used and may require multiple minutes to complete.
Note that the current project is equipped with an [Update](.github/workflows/update.yaml)
Github workflow specifically tailored to take care of this maintenance task over GitHub
runners, by utilizing their fast internet connection, and ephemeral storage.

Run `properties/update.sh -s 466 -t 468` to create/update locally in the properties local
index the properties corresponding to the Trino releases 466 (source) and 468 (target),
inclusive.

Run `properties/update.sh -s 466` to create/update locally in the properties local index
the properties corresponding to the Trino releases 466 (source) and the latest available
Trino release in the Maven central repository.

