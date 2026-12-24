# Documentation site

Build it, with the API reference, into `build/site/kait`:

```bash
./gradlew site
```

You need JDK 21 and Python 3.11 or newer on macOS or Linux; `-PsitePython=/path/to/python3` names another one. The
site's tools, pinned in `requirements.txt`, go into a virtual environment in `build/site-tools`, not onto the machine.

Look at it under the path it is published at:

```bash
python3 -m http.server 8000 --bind 127.0.0.1 --directory build/site
```

Then open <http://127.0.0.1:8000/kait/>. The site is not part of `preflight`, and nothing publishes it on its own.

## Where the text comes from

Every page is a file under `docs/`, plain Markdown that reads the same on GitHub. Two texts are here, and the build puts
the version in for `@version@` and the site's address for `@site@`:

- `home.md` is the home page. It may use the theme's tabs, since GitHub does not show it to readers.
- `llms-head.md` is the start of the site's `llms.txt`.

The rest comes from the repository:

- The menu is the list in `docs/README.md`: `##` is a tab, `###` a group in it. The sentence after a link is the page's
  description for search engines. A page that the list misses, or that has no sentence of its own, fails the build.
- The site's search leaves out the pages of the group "Evidence", which are long lists of tests.
- A link from a page to `https://ryvn-dev.github.io/kait/...` is one to a page that only the site has, such as the API
  reference. The build checks it like any other link of the site.
- The API reference is what `./gradlew apiDocs` writes from the KDoc.
- "API by name" is written by the task `siteApiNames` from that reference: one heading per name you import or write in
  `createAgent { }` and `tools { }`, with the first sentence of its KDoc, so that a search for a name finds it. The page it
  leads to is the section of `docs/` whose code uses the name most, unless `explainedIn` in `gradle/site.gradle.kts`
  names another. Write a link to a declaration as `https://ryvn-dev.github.io/kait/api/...`: the build turns it into a
  link to its own copy and fails when that page does not exist.

Coding agents get the same pages in another form:

- `llms.txt` is a short list in the format of <https://llmstxt.org/>: `llms-head.md`, then the menu with the address and
  the sentence of each page. It is not the `llms.txt` of the repository.
- `<page>/index.md` beside each page is its Markdown, with full addresses in the links.
- `llms-full.txt` is the repository's `llms-full.txt`, followed by the parts of its `llms.txt` about modules, API and routes.

The row above the title of a page is `theme/partials/actions.html`: the page's Markdown, and links that open a
conversation about it. The address of the hosted documentation server is `docsServer` in `gradle/site.gradle.kts`; to change it,
change it there, in `docs/guide/coding-agents.md` and in `docs/mcp.md`. The build fails while the first two differ.

`gradle/site.gradle.kts` copies the pages to `build/site-sources`. On the way it points links to other files of the
repository to GitHub, at the tag `v<version>` of the version in `build.gradle.kts`, and fails if such a file does not
exist. Then it builds the pages, checks that they load nothing from another host, and checks every link and anchor inside
the site. Links to other hosts are not checked. The version stands in the header of every page.

The build writes `robots.txt` too. Crawlers read that file only at the root of a host, so it takes effect when the site has
a host of its own.

Indent a list or a code block inside a list by four spaces: GitHub nests it with two as well, the site does not, so
the build fails on fewer.

`mkdocs.yml` has the settings, and `theme/` the parts of the theme that differ. To update a tool, change
`requirements.in` and run the command at its top; Mermaid, which draws the diagrams, is in `gradle/libs.versions.toml`.

## Publish it

By hand, from the commit of a release on `main`, to the branch `gh-pages`. That branch holds only the built site. Push the
tag of the release first: the site's links to GitHub point at it.

1. Build it. For an address other than `https://ryvn-dev.github.io/kait/`, add `-PsiteUrl=https://example.com/docs/`;
   the output then goes to `build/site/docs`.

    ```bash
    ./gradlew site
    ```

2. Check out `gh-pages` beside the repository. The first time, create it:

    ```bash
    git worktree add --orphan -b gh-pages ../kait-pages
    ```

    Later, `git fetch origin && git worktree add ../kait-pages gh-pages` if the directory is gone, or `git pull` in it.

3. Replace its content with the new build, look at the change, and push it:

    ```bash
    cd ../kait-pages
    git rm -r --quiet --ignore-unmatch .
    cp -R "$OLDPWD/build/site/kait/." .
    git add --all
    git status --short | head
    git commit -m "docs: publish the site for <version>"
    git push -u origin gh-pages
    ```

4. The first time only: in the repository's settings, under Pages, choose "Deploy from a branch", then `gh-pages` and
   `/ (root)`, and save.
5. Open the site after some minutes, and one page of the API reference too.

GitHub deploys the branch with a run of its own, `pages build and deployment`, listed under Actions. No workflow file is
needed for it.

## A docs server for coding agents

`docs-server/` holds a small read-only MCP server that searches and returns these pages for a coding agent. It is the npm
package `@ryvn-dev/kait`, which runs on the user's machine, and a hosted server on Cloudflare Workers. `docs/mcp.md` is its
page for users, and its own `README.md` the page of the package on npm. The site build does not build it:
[CONTRIBUTING.md](docs-server/CONTRIBUTING.md) there says how to build, test, pack and publish it.
