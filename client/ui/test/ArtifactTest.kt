package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.ui.artifacts.*
import androidx.compose.ui.graphics.Color
import kinuvo.protocol.artifact.Artboard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class ArtifactTestFixture {
    fun frame(page: String) = page.substringAfter("srcdoc=\"").substringBefore("\"></iframe>")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")

    val sample = """{"artboards":[{"id":"home","name":"Home </script><b>","width":390,"height":844,"html":"<h1>Hi</h1><script>steal()</script>"},{"id":"b","name":"B","width":800,"height":600,"html":"<p>\"x\"</p>"},{"id":"c","name":"C","width":320,"height":480,"html":"<p>c</p>"}]}"""
}

val ArtifactTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ArtifactTestFixture() } asContextForEach {
        test("active content cannot escape the opaque sandbox") {
            with(it) {
                val html = "\"></iframe><script>steal()</script>"
                val page = artifactDocument(html)
                assertTrue(page.contains("sandbox=\"allow-scripts\""))
                assertTrue(!page.contains("allow-same-origin"))
                assertTrue(!page.contains("allow-popups"))
                assertTrue(!page.contains(html))
                assertTrue(page.contains("&lt;script&gt;steal()&lt;/script&gt;"))
            }
        }

        test("policy comes before anything the artifact writes") {
            with(it) {
                val page = sandboxed("<!-- <head> --><html><head data-x='>'><title>x</title></head></html>")
                assertTrue(page.startsWith("<!doctype html><html><head><meta data-kinuvo-editor charset=\"utf-8\"><meta data-kinuvo-editor http-equiv=\"Content-Security-Policy\""))
                assertTrue(page.endsWith("</head><!-- <head> --><html><head data-x='>'><title>x</title></head></html>"))
            }
        }

        test("scripted pages get web storage before their own scripts run") {
            with(it) {
                val page = sandboxed("<script>sessionStorage.getItem('x')</script>")
                val shim = page.indexOf("['localStorage','sessionStorage']")
                assertTrue(shim in 0 until page.indexOf("</head>"))
                assertTrue(!sandboxed("<p>x</p>", script = "'nonce-abc'").contains("sessionStorage"))
            }
        }

        test("the app theme reaches the page and only the browser copy may frame") {
            with(it) {
                val viewed = artifactDocument("<p>x</p>", dark = true)
                assertTrue(viewed.contains("dataset.theme=&quot;dark&quot;"))
                assertTrue(!viewed.contains("frame-src"))
                val browser = browserDocument("<p>x</p>", dark = false)
                assertTrue(browser.contains("document.documentElement.dataset.theme=\"light\""))
                assertTrue(browser.contains("frame-src 'self' file: blob: data:;"))
                assertTrue(!sandboxed("<p>x</p>").contains("data-theme") && !sandboxed("<p>x</p>").contains("dataset.theme"))
            }
        }

        test("a saved editor policy is dropped") {
            with(it) {
                val leaked = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'nonce-0123456789abcdef0123456789abcdef'; style-src https:\">"
                assertTrue(!sandboxed("<head>$leaked</head><p>x</p>").contains("0123456789abcdef"))
            }
        }

        test("visual editing blocks the artifacts own scripts and keeps its doctype") {
            with(it) {
                val page = visualDocument("<!DOCTYPE html PUBLIC \"x\"><body onclick=\"steal()\"><script>steal()</script></body>", nonce = "abc")
                val inner = frame(page)
                assertTrue(inner.contains("script-src 'nonce-abc'"))
                assertTrue(!inner.contains("'unsafe-inline' 'unsafe-eval'"))
                assertTrue(inner.contains("<script data-kinuvo-editor nonce=\"abc\">"))
                assertTrue(inner.contains("DT=\"\\u003c!DOCTYPE html PUBLIC \\\"x\\\">\""))
                assertTrue(page.contains("sandbox=\"allow-scripts\""))
                assertTrue(!page.contains("allow-same-origin"))
                assertTrue(page.contains("e.source!==f.contentWindow"))
            }
        }

        test("the doctype is defaulted and cannot close the editor script") {
            with(it) {
                assertTrue(frame(visualDocument("<p>x</p>", "n")).contains("DT=\"\\u003c!doctype html>\""))
                val script = frame(visualDocument("<!doctype html></script><p>", "n")).substringAfter("data-kinuvo-editor nonce=\"n\">")
                assertTrue(script.indexOf("</script>") == script.length - "</script>".length)
            }
        }

        test("design canvas runs only its own script and keeps artboards read only") {
            with(it) {
                val page = designDocument(sample, nonce = "abc", background = Color(0xFF101010))
                val inner = frame(page)
                assertTrue(inner.contains("script-src 'nonce-abc'"))
                assertTrue(!inner.contains("'unsafe-inline' 'unsafe-eval'"))
                assertTrue(inner.contains("<script nonce=\"abc\">"))
                assertTrue(inner.contains("setAttribute(\"sandbox\",\"allow-same-origin\")"))
                assertTrue(!inner.contains("allow-scripts"))
                assertTrue(page.contains("sandbox=\"allow-scripts allow-same-origin\""))
                assertTrue(page.contains("e.source!==f.contentWindow"))
                assertTrue(inner.contains("background:rgb(16,16,16)"))
                assertTrue(inner.contains("pointer-events:none"))
                assertTrue(page.contains("maximum-scale=1,user-scalable=no"))
                assertTrue(!frame(artifactDocument("<p/>")).contains("user-scalable"))
                assertTrue(artifactDocument("<p/>").contains("content=\"width=device-width,initial-scale=1\""))
            }
        }

        test("the bridge forwards only design envelopes from its frame") {
            with(it) {
                val page = designDocument(sample, nonce = "abc")
                assertTrue(page.contains("d.kinuvo===\"design-edit\"&&typeof d.json===\"string\""))
                assertTrue(page.contains("d.kinuvo===\"design-open\"&&typeof d.id===\"string\""))
                assertEquals(DesignMessage.Open("a"), designMessage("""{"kinuvo":"design-open","id":"a"}"""))
                assertEquals(DesignMessage.Edit("{}"), designMessage("""{"kinuvo":"design-edit","json":"{}"}"""))
                assertEquals(null, designMessage("<p>html</p>"))
                assertEquals(null, designMessage("""{"kinuvo":"other"}"""))
            }
        }

        test("editor styles are marked so saving strips them") {
            with(it) {
                val inner = frame(designDocument(sample, nonce = "abc"))
                assertTrue(inner.contains("setAttribute(\"data-kinuvo-editor\",\"\")"))
                assertTrue(inner.contains("querySelectorAll(\"[data-kinuvo-editor]\")"))
                assertTrue(inner.contains("removeAttribute(\"contenteditable\")"))
                assertTrue(inner.contains("kinuvo:\"design-edit\""))
            }
        }

        test("design json cannot close the canvas script") {
            with(it) {
                val inner = frame(designDocument(sample, nonce = "abc"))
                val script = inner.substringAfter("<script nonce=\"abc\">")
                assertTrue(script.indexOf("</script>") == script.length - "</script></body>".length)
                assertTrue(script.contains("Home \\u003c/script>\\u003cb>"))
            }
        }

        test("an artboard is shown at its size in the normal sandbox") {
            with(it) {
                val page = artboardDocument(Artboard("b", "B", 800, 600, html = "<p>x</p>"), Color.White)
                assertTrue(page.contains("width:800px;height:600px"))
                assertTrue(page.contains("sandbox=\"allow-scripts\""))
                assertTrue(!page.contains("allow-same-origin"))
                assertTrue(page.contains("Content-Security-Policy"))
            }
        }

        test("focus and fill are baked into the canvas") {
            with(it) {
                val inner = frame(designDocument(sample, nonce = "abc", focus = "b", fill = true))
                assertTrue(inner.contains("F=\"b\",FL=true;"))
                assertTrue(frame(designDocument(sample, nonce = "abc")).contains("F=null,FL=false;"))
                assertTrue(inner.contains("script-src 'nonce-abc'"))
                assertTrue(frame(designDocument(sample, focus = "x\"</script>")).contains("F=\"x\\\"\\u003c/script>\""))
            }
        }

        test("the app reaches the canvas only through its wrapper") {
            with(it) {
                val page = designDocument(sample, nonce = "abc")
                assertTrue(page.contains("window.kinuvoReceive=function(m)"))
                assertTrue(page.contains("f.contentWindow.postMessage(JSON.parse(m),\"*\")"))
                val inner = frame(page)
                assertTrue(inner.contains("e.source===parent&&d&&d.kinuvo===\"design-apply\"&&typeof d.json===\"string\""))
                assertTrue(inner.contains("kinuvo:\"design-ready\""))
                assertTrue(page.contains("d.kinuvo===\"design-ready\"?JSON.stringify"))
                assertEquals(DesignMessage.Ready, designMessage("""{"kinuvo":"design-ready"}"""))
            }
        }

        test("delivery escapes the message into a string literal") {
            with(it) {
                val js = pageDelivery(designApply("""{"a":"</script>\n\"x\""}"""))
                assertTrue(js.startsWith("window.kinuvoReceive&&window.kinuvoReceive(\""))
                assertTrue(!js.contains("\n"))
                assertTrue(js.endsWith("\");"))
                assertEquals("design-apply", Json.parseToJsonElement(Json.parseToJsonElement("\"" + js.substringAfter("(\"").substringBeforeLast("\")")+ "\"").jsonPrimitive.content).jsonObject["kinuvo"]?.jsonPrimitive?.content)
            }
        }

        test("the deck adapter runs only in the viewed page with its own wrapper") {
            with(it) {
                val viewed = artifactDocument("<p>x</p>", deck = true)
                assertTrue(frame(viewed).contains("if(parent===window)return;"))
                assertTrue(frame(viewed).indexOf("Reveal.getIndices") in 0 until frame(viewed).indexOf("</head>"))
                assertTrue(viewed.contains("window.kinuvoReceive=function(m)"))
                assertTrue(viewed.contains("d.kinuvo===\"deck\"?JSON.stringify(d)"))
                assertTrue(viewed.contains("sandbox=\"allow-scripts\""))
                assertTrue(!viewed.contains("allow-same-origin"))
                for (page in listOf(artifactDocument("<p>x</p>"), browserDocument("<p>x</p>", dark = false), visualDocument("<p>x</p>", nonce = "abc"))) {
                    assertTrue(!page.contains("Reveal.getIndices") && !page.contains("deck-apply"))
                }
                assertTrue(!artifactDocument("<p>x</p>").contains("kinuvoReceive"))
            }
        }
    }
}
