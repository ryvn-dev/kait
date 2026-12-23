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

There is no text to edit here:

- The home page is `README.md`, and every other page is a file under `docs/`.
- The menu is the list in `docs/README.md`. A page that the list misses fails the build.
- The API reference is what `./gradlew apiDocs` writes from the KDoc.
- `llms.txt` and `llms-full.txt` are served as they are.

`gradle/site.gradle.kts` copies the pages to `build/site-sources`. On the way it points links to other files of the
repository to GitHub, on `main`, and fails if such a file does not exist. Then it builds the pages, checks that they load
nothing from another host, and checks every link and anchor inside the site. Links to other hosts are not checked.

Indent a list or a code block inside a list by four spaces: GitHub nests it with two as well, the site does not, so
the build fails on fewer.

`mkdocs.yml` has the settings, and `theme/` the parts of the theme that differ. To update a tool, change
`requirements.in` and run the command at its top; Mermaid, which draws the diagrams, is in `gradle/libs.versions.toml`.

## Publish it

By hand, from the commit of a release on `main`, to the branch `gh-pages`. That branch holds only the built site.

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

`docs-server/` holds a prototype of a small read-only server that searches and returns these pages for a coding agent.
Nothing builds or deploys it; its own `README.md` says how to try it.
