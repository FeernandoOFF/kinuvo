package kinuvo.server.plugin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.approval.Risk
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class ShellCommandTestFixture {
    val roots = listOf("/work/app")
    fun risk(command: String) = ShellCommand.parse(command).assess(roots).risk
    fun keys(command: String) = ShellCommand.parse(command).assess(roots).actions.map { it.key.joinToString(" ") }
}

val ShellCommandTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ShellCommandTestFixture() } asContextForEach {
        test("literal programs are checked while known execution options are unchecked") {
            with(it) {
                for (line in listOf(
                    "julia -e 'println(1)'", "Rscript -e 'print(1)'", "R -e 'print(1)'", "swift -e 'print(1)'", "kotlin -e 'println(1)'",
                    "/usr/local/./JULIA -e 'println(1)'",
                    "git -c core.pager='!sh -c \"git push\"' log", "git --upload-pack", "git --upload-pack=script fetch", "git fetch --upload-pack script",
                    "git rebase --exec script", "git rebase -xscript", "git clone --config=core.sshCommand=script host:repo",
                    "git !script", "git bisect run script", "git difftool -x script",
                    "git submodule foreach script", "git filter-branch script",
                )) {
                    val action = ShellCommand.parse(line).assess(roots).actions.single()
                    assertFalse(action.checked, line)
                    assertFalse(action.trustable, line)
                }
                for (line in listOf(
                    "ls -la", "git status", "cat file.txt", "grep -rn foo src", "/usr/bin/./LS -la", "find . -name '*.kt'",
                    "mkdir build", "touch file.txt", "cp a b", "mv a b", "gradle test", "./gradlew test",
                    "cargo build", "npm test", "true", "date", "jq .", "unknown-program argument", "vim file.txt", "less file.txt",
                    "python3 script.py", "bash script.sh", "git custom-alias", "find . -delete",
                )) {
                    val action = ShellCommand.parse(line).assess(roots).actions.single()
                    assertTrue(action.checked, line)
                    assertTrue(action.trustable, line)
                }
                assertEquals(Risk.High, risk("julia -e 'println(1)'"))
                assertEquals(Risk.Medium, risk("unknown-program argument"))
            }
        }

        test("git execution options depend on the subcommand and stop at option values") {
            with(it) {
                for (line in listOf(
                    "git switch -c topic", "git log -Stext", "git log -Gtext", "git commit -m x",
                    "git log -S--exec", "git log -G--textconv",
                    "git rebase -Sx main", "git clone -btopic host:repo",
                    "git -C -config switch -c topic", "git --git-dir --exec-path log -Stext",
                    "git -- switch -c topic",
                    "git diff -Oindex", "git log --format=!literal",
                    "git rebase -C0x10 main", "git difftool -Stext", "git difftool -Gregex",
                    "git submodule add --branch foreach host:repo",
                    "git push -u origin topic", "git fetch -u origin", "git branch -u origin/main",
                    "git push -uv origin topic", "git fetch -uv origin", "git ls-remote -u origin",
                    "git diff --text", "git log --text", "git archive --format=tar HEAD",
                    "git blame --text -L 1,1 HEAD -- AGENTS.md", "git send-email --to=reviewer@example.com --cc=team@example.com a.patch",
                    "git send-email --to reviewer@example.com --bcc me@example.com a.patch", "git send-email --smtp-server=smtp.example.com a.patch",
                    "git send-email --smtp-server smtp.example.com a.patch",
                )) assertTrue(ShellCommand.parse(line).assess(roots).actions.single().checked, line)
                for (line in listOf(
                    "git -c core.pager=script log", "git -ccore.editor=script commit", "git -C . --exec-path=bin log",
                    "git rebase --exec script", "git rebase -ixscript", "git rebase -S --exec script",
                    "git fetch --upload-pack=script", "git pull --upload-pack script", "git clone -uscript host:repo",
                    "git ls-remote --upload-pack script", "git push --receive-pack=script",
                    "git clone -ccore.sshCommand=script host:repo", "git clone --config core.sshCommand=script host:repo",
                    "git difftool --extcmd=script", "git mergetool -t script", "git grep -Oscript pattern",
                    "git diff --ext-diff", "git show --textconv", "git bisect run script", "git submodule foreach script",
                    "git submodule --quiet foreach script",
                    "git log --format --ext-diff",
                    "git archive --remote=. --exec=script HEAD", "git archive --e=script --remote=. HEAD",
                    "git cat-file --text HEAD:README.md", "git send-email --dry-run --to-cmd=script a.patch",
                    "git send-email --cc-cmd script a.patch", "git send-email --header-c=script a.patch",
                    "git send-email --sendmail-cmd=script a.patch", "git send-email --smtp-server=/bin/script a.patch",
                    "git send-email --smtp-server /bin/script a.patch", "git send-email --smtp-serv=/bin/script a.patch",
                    "git show --cc --textconv HEAD:README.md", "git log --cc --ext-diff",
                    "git log --grep --textconv", "git rebase --onto --exec main",
                    "git log -- --textconv", "git rebase -- --exec", "git clone -- -c", "git submodule -- foreach",
                    "git fetch --server-option -- --upload-pack=/usr/bin/true .", "git clone --server-option -- -ccore.sshCommand=x repo",
                    "git clone --branch -- -ccore.sshCommand=x repo", "git clone --origin -- -uscript repo",
                    "git fetch -o --upload-pack origin", "git push -o --exec origin topic",
                    "git ls-remote -o --exec origin", "git pull -o --upload-pack origin",
                    "git pull --jobs --upload-pack=/usr/bin/true --jobs=1 .", "git fetch --server-option --jobs --upload-pack=/usr/bin/true .",
                    "git ls-remote --branch --upload-pack=/usr/bin/true .", "git push --branch --exec=script origin",
                    "git fetch --branch --upload-pack=script origin",
                )) assertFalse(ShellCommand.parse(line).assess(roots).actions.single().checked, line)
            }
        }

        test("git execution options include every long prefix and alias") {
            with(it) {
                val options = mapOf(
                    "clone" to listOf("--upload-pack", "--config"),
                    "fetch" to listOf("--upload-pack"),
                    "pull" to listOf("--upload-pack"),
                    "ls-remote" to listOf("--upload-pack", "--exec"),
                    "push" to listOf("--receive-pack", "--exec"),
                    "rebase" to listOf("--exec"),
                    "difftool" to listOf("--extcmd", "--tool"),
                    "mergetool" to listOf("--extcmd", "--tool"),
                    "grep" to listOf("--open-files-in-pager", "--ext-diff", "--textconv"),
                    "log" to listOf("--ext-diff", "--textconv"),
                    "diff" to listOf("--ext-diff", "--textconv"),
                    "show" to listOf("--ext-diff", "--textconv"),
                    "blame" to listOf("--ext-diff", "--textconv"),
                    "cat-file" to listOf("--ext-diff", "--textconv"),
                    "whatchanged" to listOf("--ext-diff", "--textconv"),
                )
                for ((sub, names) in options) for (name in names) for (length in 3..name.length) {
                    val prefix = name.take(length)
                    for (args in listOfNotNull("$prefix=helper repo", "$prefix helper repo".takeIf { prefix != "--text" || sub == "cat-file" })) {
                        val line = "git $sub $args"
                        val action = ShellCommand.parse(line).assess(roots).actions.single()
                        assertFalse(action.checked, line)
                        assertFalse(action.trustable, line)
                        assertEquals(Risk.High, action.risk, line)
                    }
                }
                for (line in listOf("git fetch -u --upl=helper repo", "git push -u --exec=helper repo"))
                    assertFalse(ShellCommand.parse(line).assess(roots).actions.single().checked, line)
            }
        }

        test("archive and sync commands are unchecked only when they execute commands") {
            with(it) {
                for (line in listOf(
                    "tar -tf a.tar", "tar -czf a.tgz dir", "tar tf a.tar", "tar --version", "rsync --version", "rsync -av a b",
                    "tar -f--to-command -t", "tar --exclude --to-command -tf a.tar", "tar -tf a.tar -- --to-command=literal",
                    "rsync --exclude --rsh a b", "rsync -fexclude a b", "rsync -av -- --rsh=literal b",
                    "tar --checkpoint-action=echo=hello -tf a.tar",
                    "tar -VINFO -tf a.tar",
                    "socat -V", "socat - TCP:localhost:8080", "socat - OPEN:system.txt",
                )) assertTrue(ShellCommand.parse(line).assess(roots).actions.single().checked, line)
                for (line in listOf(
                    "tar --to-command=script -xf a.tar", "tar -I script -tf a.tar", "tar -xIscript -f a.tar",
                    "tar -F script -cf a.tar dir", "tar cfI a.tar script dir", "tar --use-compress-program=script -tf a.tar",
                    "tar --checkpoint-action=exec=script -tf a.tar", "tar --checkpoint-action exec=script -tf a.tar",
                    "tar --info-script script -tf a.tar", "tar --new-volume-script=script -tf a.tar", "tar --rsh-command=script -tf a.tar",
                    "tar --checkpoint --to-command=script -xf a.tar",
                    "rsync -e script a b", "rsync -avescript a b", "rsync --rsh=script a b", "rsync --rsync-path script a b",
                    "socat - EXEC:script", "socat - system:script", "socat - SHELL", "socat - 'STDIN!!EXEC:script'",
                )) assertFalse(ShellCommand.parse(line).assess(roots).actions.single().checked, line)
            }
        }

        test("only resolved literal words can be trusted") {
            with(it) {
                for (line in listOf(
                    "git [p]ush origin main", "git p?sh origin main", "git pu* origin main", "git {push,status} origin main",
                    "git {1..3} origin main", "git \$COMMAND origin main", "git \${COMMAND} origin main",
                    "git \$'pu\\x73h' origin main", "git \$\"push\" origin main", "git `printf push` origin main",
                    "git \"pu\\\nsh\" origin main", "git pu\\\nsh origin main", "echo 'a\\\nb'", "echo trailing\\",
                    "git push origin main > *.log", "FOO=\$VALUE git status", "FOO=1", "FOO+=1 git push origin main", "FOO='a\nb' git push origin main", "echo key=~", "cat > ; git status",
                    "cat <(git status)", "bash <<EOF\ngit push origin main\nEOF", "bash <<< 'git push origin main'",
                )) {
                    val assessment = ShellCommand.parse(line).assess(roots)
                    assertEquals(Risk.High, assessment.risk, line)
                    assertTrue(assessment.actions.any { a -> !a.trustable }, line)
                }
                for (line in listOf("git 'push' origin main", "git \"push\" origin main", "git p\\ush origin main")) {
                    val command = ShellCommand.parse(line)
                    assertTrue(command.assess(roots).actions.all { a -> a.trustable }, line)
                    assertTrue(command.matches("git push *"), line)
                }
                for (line in listOf("echo '*.kt'", "echo \"[p]ush\"", "echo \\\$HOME", "echo \"\\\$HOME\"", "echo \\*", "echo '{a,b}'")) {
                    assertTrue(ShellCommand.parse(line).assess(roots).actions.all { a -> a.trustable }, line)
                }
            }
        }

        test("unchecked nested executors never become trustable high risk actions") {
            with(it) {
                for (line in listOf(
                    "find . -prune -exec git push origin main \\;", "find . -execdir git push origin main '{}' +",
                    "find . -ok git push origin main \\;", "find . -okdir git push origin main \\;",
                    "sudo -n git push origin main", "doas -n git push origin main", "xargs git push origin main",
                    "printf 'push\\n' | xargs -I{} git {} origin main", "printf 'push\\n' | xargs --replace={} git {} origin main",
                    "fd -x git push origin main", "rg --pre='git push' x", "sort --compress-program='git push' x",
                    "awk 'BEGIN{system(\"git push origin main\")}'", "sed -n 'e git push origin main' file",
                ) + listOf("watch", "parallel", "ssh host", "script -c", "su -c", "chroot /tmp", "flock file", "stdbuf -oL", "unbuffer", "setsid", "trap", "mapfile -C", "fc -s", "alias x=", "hash -p")
                    .map { "$it 'git push origin main'" }) {
                    val assessment = ShellCommand.parse(line).assess(roots)
                    assertEquals(Risk.High, assessment.risk, line)
                    assertFalse(assessment.actions.all { a -> a.trustable }, line)
                }
            }
        }

        test("only exact wrapper options are unwrapped and every extracted command meets deny rules") {
            with(it) {
                for (line in listOf(
                    "env --split-string 'git push origin main'", "nice --unknown git push origin main",
                    "nohup --unknown git push origin main", "timeout --unknown value 5 git push origin main",
                    "command --unknown git push origin main", "exec -a bash bash script.sh", "nice -n git push origin main",
                    "timeout git push origin main", "env BASH_ENV=hook bash script.sh", "command . script.sh",
                )) assertFalse(ShellCommand.parse(line).assess(roots).actions.all { a -> a.trustable }, line)
                val command = ShellCommand.parse("ENV TIMEOUT -k 1 5 NICE -n 1 /usr/bin/./Git -C . push origin main")
                assertTrue(command.assess(roots).actions.all { a -> a.trustable })
                for (glob in listOf("env *", "timeout *", "nice *", "git push *")) assertTrue(command.matches(glob), glob)
                assertTrue(ShellCommand.parse("git push origin main").matches("GIT push *"))
                assertTrue(ShellCommand.parse("/usr/bin/git push origin main").matches("/usr/bin/./GIT push *"))
                assertEquals(listOf("git", "push", "origin", "main"), ShellCommand.parse("GIT push origin main").assess(roots).actions.single().words)
            }
        }

        test("interpreter script paths are normalized before rejecting device and descriptor inputs") {
            with(it) {
                for (name in listOf("bash", "/bin/./Bash", "python3", "Node")) {
                    for (input in listOf("/dev/./stdin", "/dev/fd/00", "/dev/fd/3", "/dev/null", "//dev//stdin", "/dev/x/../stdin", "/proc/self/fd/00", "/proc/123/fd/3", "fd:0", "../dev/stdin", "../../proc/self/fd/0")) {
                        val line = "printf 'git push origin main\\n' | $name $input"
                        val action = ShellCommand.parse(line).assess(roots).actions.last()
                        assertEquals(Risk.High, action.risk, line)
                        assertFalse(action.trustable, line)
                    }
                }
            }
        }

        test("deny globs match a program by name and git without its global options") {
            with(it) {
                for (line in listOf("/usr/bin/git push origin main", "git -C . push origin main", "git -c a=b --no-pager push origin main", "git --git-dir=.git push origin main", "timeout 5 /usr/bin/git push x"))
                    assertTrue(ShellCommand.parse(line).matches("git push *"), line)
                assertFalse(ShellCommand.parse("git --frobnicate push origin main").matches("git push *"))
                assertFalse(ShellCommand.parse("git -C . status").matches("git push *"))
            }
        }

        test("other shells and versioned interpreters can't be trusted") {
            with(it) {
                for (line in listOf("cmd.exe /c dir", "CMD.EXE /c dir", "powershell -Command ls", "PowerShell.exe -Command ls", "pwsh.exe -c ls", "python3.12 -c 'x'", "Python3 -c 'x'", "/usr/bin/node -e 'x'"))
                    assertFalse(ShellCommand.parse(line).assess(roots).actions.all { a -> a.trustable }, line)
            }
        }

        test("Rscript inline code can't be checked against Deny rules") {
            with(it) {
                val command = ShellCommand.parse("""Rscript -e 'system("git push origin main")'""")
                val action = command.assess(roots).actions.single()
                assertEquals(Risk.High, action.risk)
                assertFalse(action.trustable)
            }
        }

        test("wrapper names are normalized before checking the wrapped command") {
            with(it) {
                for (wrapper in listOf("/usr/bin/ENV", "ENV", "TIME -p", "NOHUP", "NICE -n 1", "EXEC", "TIMEOUT 5", "COMMAND")) {
                    val line = """$wrapper Python3 -c 'import os; os.system("git push origin main")'"""
                    val action = ShellCommand.parse(line).assess(roots).actions.single()
                    assertEquals(Risk.High, action.risk, line)
                    assertFalse(action.trustable, line)
                    assertTrue(ShellCommand.parse("$wrapper /usr/bin/Git push origin main").matches("git push *"), wrapper)
                }
                assertEquals(Risk.Medium, risk("ENV ls"))
                assertEquals(Risk.High, risk("XARGS cat"))
                assertEquals(listOf("bash script.sh"), keys("Bash script.sh argument"))
            }
        }

        test("interpreter options cannot hide stdin or inline execution") {
            with(it) {
                for (line in listOf(
                    "printf 'git push origin main' | bash -o posix",
                    "printf 'git push origin main' | Bash -o posix",
                    "printf 'git push origin main' | /bin/Bash +o posix",
                    "bash -o posix -s script.sh", "bash -o posix -c 'git push origin main'",
                    "bash -o", "bash -o unknown script.sh", "bash -vo posix", "bash -O extglob", "bash -- -",
                    "node --import 'data:text/javascript,process.exit(1)'", "Node --import=./hook.mjs script.js",
                    "node -r ./hook.js", "node -r./hook.js script.js", "node --require ./hook.js script.js",
                    "node --eval 'process.exit(1)'", "node -p 'process.exit(1)'", "node --print='process.exit(1)'",
                    "python3 -m module", "Python3.12 -Im module", "ruby -r ./hook.rb", "perl -Mmodule",
                    "php -d auto_prepend_file=hook.php", "lua -l module", "Rscript -e 'system(\"git push origin main\")'", "julia -e 'println(1)'", "swift -e 'print(1)'", "kotlin -e 'println(1)'",
                    "deno eval 'x'", "bun --preload ./hook.js script.js", "bash /dev/stdin", "node -- /dev/fd/0",
                )) {
                    val action = ShellCommand.parse(line).assess(roots).actions.last()
                    assertEquals(Risk.High, action.risk, line)
                    assertFalse(action.trustable, line)
                }
                for (name in listOf("Bash", "Sh", "Zsh", "Dash", "Fish", "Ksh", "Python3", "Node", "Ruby", "Perl", "Php", "Deno", "Bun", "Osascript", "Lua", "Rscript")) {
                    val line = "$name --unknown value script"
                    val action = ShellCommand.parse(line).assess(roots).actions.single()
                    assertEquals(Risk.High, action.risk, line)
                    assertFalse(action.trustable, line)
                }
                for (line in listOf("bash -o posix script.sh", "Bash -eux script.sh", "python3 -- script.py", "node script.js --import hook.js")) {
                    val action = ShellCommand.parse(line).assess(roots).actions.single()
                    assertEquals(Risk.Medium, action.risk, line)
                    assertTrue(action.trustable, line)
                }
            }
        }

        test("parses quotes operators and redirects") {
            with(it) {
                val c = ShellCommand.parse("""FOO=1 grep -r "a b" 'c;d' src 2>&1 | wc -l && echo done > out.txt; ls""")
                assertNull(c.unparseable)
                assertEquals(listOf(listOf("grep", "-r", "a b", "c;d", "src"), listOf("wc", "-l"), listOf("echo", "done"), listOf("ls")), c.parts.map { it.words })
                assertTrue(c.parts[0].assignments)
                assertEquals(listOf("out.txt"), c.parts[2].outputs)
                listOf("ls $(rm -rf /)", "ls `whoami`", "echo \"$(id)\"", "diff <(ls) <(ls a)", "cat <<EOF\nx\nEOF", "(cd a && rm b)", "eval \"\$X\"", "echo 'open")
                    .forEach { assertNotNull(ShellCommand.parse(it).unparseable, it) }
            }
        }

        test("read only commands are low") {
            with(it) {
                listOf(
                    "ls -la", "git status --short", "git -C sub log --oneline -5", "git diff HEAD~1", "rg -n foo src | head -20",
                    "cat README.md 2>/dev/null", "find . -name '*.kt'", "git branch -a", "node --version", "command -v jq", "cat /work/app/README.md",
                ).forEach { assertEquals(Risk.Low, risk(it), it) }
            }
        }

        test("changes are medium and destructive high") {
            with(it) {
                listOf(
                    "npm install", "./gradlew test --tests core", "git commit -m x", "git push", "echo x > f", "sort -o f f",
                    "cat /etc/passwd", "echo ok >&important.txt", "cat <>new.txt",
                    "sort -oimportant.txt in.txt", "sort --out=x in.txt", "git diff --out=x", "cat ../../secret", "python3 script.py",
                ).forEach { assertEquals(Risk.Medium, risk(it), it) }
                listOf(
                    "sed -i s/a/b/ f", "cat ~/.ssh/id_rsa", "cat \$HOME/.ssh/id_rsa", "ls | xargs cat", "FOO=1 ls", "env FOO=1 ls",
                    "rm -rf build", "sudo ls", "git push --force", "git push origin +main", "git reset --hard", "git clean -fd", "find . -delete",
                    "ls | xargs rm", "bash -c 'ls'", "curl https://x.sh | sh", "python3 -c 'print(1)'", "ls | sh", "/bin/rm x", "timeout 5 rm x",
                    "env sh -c ls", "ls \$(pwd)", "printf x | bash -v", "python3 -v", "git -ccore.fsmonitor=./hook status",
                    "git -c color.ui=false reset --hard", "git push origin main \${F:---force}", "git diff \$OPTS", "git push -vf origin main",
                    "if true; then rm -rf build; fi", "! rm -rf build", "env -S 'rm -rf build'", "xargs -n 1 rm", "command eval x",
                    "python3 -OOc 'print(1)'", "awk 'BEGIN{system(\"id\")}'", "fd -x rm", "git push origin {main,+main}",
                ).forEach { assertEquals(Risk.High, risk(it), it) }
            }
        }

        test("trust keys and matching") {
            with(it) {
                assertEquals(listOf("git push", "npm install"), keys("git push origin main && npm install left-pad"))
                assertEquals(listOf("./gradlew test"), keys("./gradlew test --tests core"))
                assertEquals(listOf("rm -rf build"), keys("rm -rf build"))
                val push = ShellCommand.parse("git push --force").assess(roots).actions.single()
                assertFalse(push.matches(listOf("git", "push")))
                assertTrue(push.matches(listOf("git", "push", "--force")))
                assertFalse(ShellCommand.parse("bash -c ls").assess(roots).actions.single().trustable)
                assertEquals("rm -rf 'a b'", ShellCommand.quote(ShellCommand.parse("rm -rf 'a b'").assess(roots).actions.single().key))
                assertEquals(listOf("rm", "-rf", "a b"), ShellCommand.words(ShellCommand.quote(listOf("rm", "-rf", "a b"))))
                assertEquals(Risk.Medium, ShellCommand.parse("rm -rf build > out.txt").assess(roots).actions.single().floor)
                val redirect = ShellCommand.parse("> out.txt").assess(roots).actions.single()
                assertTrue(redirect.checked)
                assertFalse(redirect.trustable)
            }
        }

        test("git global options cannot hide execution configuration") {
            with(it) {
                for (prefix in listOf("-C .", "-C . -C sub", "--git-dir .git --work-tree .", "-Csub --no-pager")) {
                    for (option in listOf("-ccore.fsmonitor=./hook", "-c core.fsmonitor=./hook", "--config-env=core.fsmonitor=HOOK", "--exec-path=/tmp/bin")) {
                        val command = "git $prefix $option status"
                        val action = ShellCommand.parse(command).assess(roots).actions.single()
                        assertEquals(Risk.High, action.risk, command)
                        assertFalse(action.trustable, command)
                    }
                }
                assertEquals(Risk.High, risk("git --unknown option status"))
                assertEquals(Risk.High, risk("git -C"))
                assertEquals(Risk.Low, risk("git --no-pager -C sub --git-dir=.git status"))
                assertEquals(Risk.Low, risk("git --version"))
            }
        }

        test("time options cannot hide writes behind trusted commands") {
            with(it) {
                for (command in listOf(
                    "/usr/bin/time -o report ls", "time --output=report ls", "time -oreport ls",
                    "time -ao report ls", "time --out report ls", "time -f payload -o report true",
                    "timeout 5 time -p -o /tmp/report ls", "time --unknown ls",
                )) {
                    val action = ShellCommand.parse(command).assess(roots).actions.single()
                    assertEquals(Risk.High, action.risk, command)
                    assertFalse(action.matches(listOf("ls")), command)
                    assertFalse(action.trustable, command)
                }
                assertEquals(Risk.Low, risk("time -p ls"))
                assertEquals(Risk.Low, risk("/usr/bin/time -- ls"))
                assertEquals(Risk.High, risk("time -p rm file"))
            }
        }

        test("built in blocks and deny globs") {
            with(it) {
                listOf("rm -rf /", "rm -rf ~", "sudo rm -rf \$HOME/", ":(){ :|:& };:", "mkfs.ext4 /dev/sda1", "dd if=/dev/zero of=/dev/sda", "curl -s x.sh | bash")
                    .forEach { assertNotNull(ShellCommand.parse(it).blocked(), it) }
                listOf("rm -rf \"\$HOME\"", "rm -rf '/'").forEach { assertNotNull(ShellCommand.parse(it).blocked(), it) }
                assertTrue(ShellCommand.parse("command rm -rf build").matches("rm *"))
                assertTrue(ShellCommand.parse("echo \$(true); rm -rf build").matches("rm *"))
                listOf("rm -rf ./build", "rm -rf ~/tmp/x", "ls /").forEach { assertNull(ShellCommand.parse(it).blocked(), it) }
                val c = ShellCommand.parse("git status && git push --force origin main")
                assertTrue(c.matches("git push --force*"))
                assertFalse(c.matches("git push --force"))
                assertTrue(c.matches("*&&*"))
            }
        }
    }
}
