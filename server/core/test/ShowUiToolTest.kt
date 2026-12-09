package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import dev.ynagai.a2ui.core.protocol.A2uiJson
import dev.ynagai.a2ui.core.protocol.CatalogDefinition
import kinuvo.server.tools.ShowUiTool
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.surface.UiCatalog
import kotlinx.serialization.json.*
import kotlin.test.*
import kinuvo.app.surface.surfaceCatalog

private class ShowUiToolTestFixture {
    val catalog = ProtocolJson.decodeFromString(UiCatalog.serializer(), """
        {"catalogId":"kinuvo:test","protocolVersion":"1.0","components":{"Text":{
          "type":"object","properties":{"component":{"const":"Text"},"text":{"type":"string"}},
          "required":["component","text"]}},"${'$'}defs":{"anyComponent":{"oneOf":[{"${'$'}ref":"#/components/Text"}]}}}
    """)
    val tool = ShowUiTool(listOf(catalog))
    fun args(message: String) = ProtocolJson.parseToJsonElement("""{"messages":[$message]}""").jsonObject
    fun create(component: String = "Text", id: String = "root") = """
        {"createSurface":{"surfaceId":"form","catalogId":"kinuvo:test",
          "components":[{"id":"$id","component":"$component","text":"Hello"}]}}
    """

    val basicCatalog = ProtocolJson.decodeFromString(UiCatalog.serializer(), """{"${'$'}schema":"https://json-schema.org/draft/2020-12/schema","${'$'}id":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json","protocolVersion":"1.0","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json","components":{"Text":{"type":"object","properties":{"component":{"const":"Text"},"text":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"variant":{"type":"string","enum":["caption","body"],"default":"body"},"weight":{"type":"number"}},"required":["component","text"]},"Image":{"type":"object","properties":{"component":{"const":"Image"},"url":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"fit":{"type":"string","enum":["contain","cover","fill","none","scaleDown"],"default":"fill"},"variant":{"type":"string","enum":["icon","avatar","smallFeature","mediumFeature","largeFeature","header"],"default":"mediumFeature"},"weight":{"type":"number"}},"required":["component","url"]},"Icon":{"type":"object","properties":{"component":{"const":"Icon"},"name":{"oneOf":[{"type":"string","enum":["accountCircle","add","arrowBack","arrowForward","attachFile","calendarToday","call","camera","check","close","delete","download","edit","event","error","fastForward","favorite","favoriteOff","folder","help","home","info","locationOn","lock","lockOpen","mail","menu","moreVert","moreHoriz","notificationsOff","notifications","pause","payment","person","phone","photo","play","print","refresh","rewind","search","send","settings","share","shoppingCart","skipNext","skipPrevious","star","starHalf","starOff","stop","upload","visibility","visibilityOff","volumeDown","volumeMute","volumeOff","volumeUp","warning"]},{"type":"object","properties":{"svgPath":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"}},"required":["svgPath"],"additionalProperties":false},{"${'$'}ref":"common_types.json#/${'$'}defs/DataBinding"}]},"weight":{"type":"number"}},"required":["component","name"]},"Video":{"type":"object","properties":{"component":{"const":"Video"},"url":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"posterUrl":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"weight":{"type":"number"}},"required":["component","url"]},"AudioPlayer":{"type":"object","properties":{"component":{"const":"AudioPlayer"},"url":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"weight":{"type":"number"}},"required":["component","url"]},"Row":{"type":"object","properties":{"component":{"const":"Row"},"children":{"${'$'}ref":"common_types.json#/${'$'}defs/ChildList"},"justify":{"type":"string","enum":["center","end","spaceAround","spaceBetween","spaceEvenly","start","stretch"],"default":"start"},"align":{"type":"string","enum":["start","center","end","stretch"],"default":"stretch"},"weight":{"type":"number"}},"required":["component","children"]},"Column":{"type":"object","properties":{"component":{"const":"Column"},"children":{"${'$'}ref":"common_types.json#/${'$'}defs/ChildList"},"justify":{"type":"string","enum":["start","center","end","spaceBetween","spaceAround","spaceEvenly","stretch"],"default":"start"},"align":{"type":"string","enum":["center","end","start","stretch"],"default":"stretch"},"weight":{"type":"number"}},"required":["component","children"]},"List":{"type":"object","properties":{"component":{"const":"List"},"children":{"${'$'}ref":"common_types.json#/${'$'}defs/ChildList"},"direction":{"type":"string","enum":["vertical","horizontal"],"default":"vertical"},"align":{"type":"string","enum":["start","center","end","stretch"],"default":"stretch"},"weight":{"type":"number"}},"required":["component","children"]},"Card":{"type":"object","properties":{"component":{"const":"Card"},"child":{"${'$'}ref":"common_types.json#/${'$'}defs/Child"},"weight":{"type":"number"}},"required":["component","child"]},"Tabs":{"type":"object","properties":{"component":{"const":"Tabs"},"tabs":{"type":"array","minItems":1,"items":{"type":"object","properties":{"child":{"${'$'}ref":"common_types.json#/${'$'}defs/Child"}},"required":["title","child"],"additionalProperties":false}},"weight":{"type":"number"}},"required":["component","tabs"]},"Modal":{"type":"object","properties":{"component":{"const":"Modal"},"trigger":{"${'$'}ref":"common_types.json#/${'$'}defs/Child"},"content":{"${'$'}ref":"common_types.json#/${'$'}defs/Child"},"weight":{"type":"number"}},"required":["component","trigger","content"]},"Divider":{"type":"object","properties":{"component":{"const":"Divider"},"axis":{"type":"string","enum":["horizontal","vertical"],"default":"horizontal"},"weight":{"type":"number"}},"required":["component"]},"Button":{"type":"object","allOf":[{"${'$'}ref":"common_types.json#/${'$'}defs/Checkable"},{"type":"object","properties":{"component":{"const":"Button"},"child":{"${'$'}ref":"common_types.json#/${'$'}defs/Child"},"variant":{"type":"string","enum":["default","primary","borderless"],"default":"default"},"action":{"${'$'}ref":"common_types.json#/${'$'}defs/Action"},"weight":{"type":"number"}},"required":["component","child","action"]}]},"TextField":{"type":"object","allOf":[{"${'$'}ref":"common_types.json#/${'$'}defs/Checkable"},{"type":"object","properties":{"component":{"const":"TextField"},"label":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"placeholder":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"variant":{"type":"string","enum":["longText","number","shortText","obscured"],"default":"shortText"},"weight":{"type":"number"}},"required":["component","label"]}]},"CheckBox":{"type":"object","allOf":[{"${'$'}ref":"common_types.json#/${'$'}defs/Checkable"},{"type":"object","properties":{"component":{"const":"CheckBox"},"label":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicBoolean"},"weight":{"type":"number"}},"required":["component","label","value"]}]},"ChoicePicker":{"type":"object","allOf":[{"${'$'}ref":"common_types.json#/${'$'}defs/Checkable"},{"type":"object","properties":{"component":{"const":"ChoicePicker"},"label":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"variant":{"type":"string","enum":["multipleSelection","mutuallyExclusive"],"default":"mutuallyExclusive"},"options":{"type":"array","items":{"type":"object","properties":{"label":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"value":{"type":"string"}},"required":["label","value"],"additionalProperties":false}},"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicStringList"},"displayStyle":{"type":"string","enum":["checkbox","chips"],"default":"checkbox"},"filterable":{"type":"boolean","default":false},"weight":{"type":"number"}},"required":["component","options","value"]}]},"Slider":{"type":"object","allOf":[{"${'$'}ref":"common_types.json#/${'$'}defs/Checkable"},{"type":"object","properties":{"component":{"const":"Slider"},"label":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"min":{"type":"number","default":0},"max":{"type":"number"},"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicNumber"},"steps":{"type":"integer","minimum":1},"weight":{"type":"number"}},"required":["component","value","max"]}]},"DateTimeInput":{"type":"object","allOf":[{"${'$'}ref":"common_types.json#/${'$'}defs/Checkable"},{"type":"object","properties":{"component":{"const":"DateTimeInput"},"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"enableDate":{"type":"boolean","default":false},"enableTime":{"type":"boolean","default":false},"min":{"allOf":[{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},{"if":{"type":"string"},"then":{"oneOf":[{"format":"date"},{"format":"time"},{"format":"date-time"}]}}]},"max":{"allOf":[{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},{"if":{"type":"string"},"then":{"oneOf":[{"format":"date"},{"format":"time"},{"format":"date-time"}]}}]},"label":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"weight":{"type":"number"}},"required":["component","value"]}]}},"functions":{"required":{"type":"object","returnType":"validationResult","properties":{"call":{"const":"required"},"args":{"type":"object","properties":{"value":{}},"required":["value"],"unevaluatedProperties":false}},"required":["call","args"]},"regex":{"type":"object","returnType":"validationResult","properties":{"call":{"const":"regex"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"pattern":{"type":"string"}},"required":["value","pattern"],"unevaluatedProperties":false}},"required":["call","args"]},"length":{"type":"object","returnType":"validationResult","properties":{"call":{"const":"length"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"min":{"type":"integer","minimum":0},"max":{"type":"integer","minimum":0}},"required":["value"],"anyOf":[{"required":["min"]},{"required":["max"]}],"unevaluatedProperties":false}},"required":["call","args"]},"numeric":{"type":"object","returnType":"validationResult","properties":{"call":{"const":"numeric"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicNumber"},"min":{"type":"number"},"max":{"type":"number"}},"required":["value"],"anyOf":[{"required":["min"]},{"required":["max"]}],"unevaluatedProperties":false}},"required":["call","args"]},"email":{"type":"object","returnType":"validationResult","properties":{"call":{"const":"email"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"}},"required":["value"],"unevaluatedProperties":false}},"required":["call","args"]},"formatString":{"type":"object","returnType":"string","properties":{"call":{"const":"formatString"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"}},"required":["value"],"unevaluatedProperties":false}},"required":["call","args"]},"formatNumber":{"type":"object","returnType":"string","properties":{"call":{"const":"formatNumber"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicNumber"},"decimals":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicNumber"},"grouping":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicBoolean"}},"required":["value"],"unevaluatedProperties":false}},"required":["call","args"]},"formatCurrency":{"type":"object","returnType":"string","properties":{"call":{"const":"formatCurrency"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicNumber"},"currency":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"decimals":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicNumber"},"grouping":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicBoolean"}},"required":["currency","value"],"unevaluatedProperties":false}},"required":["call","args"]},"formatDate":{"type":"object","returnType":"string","properties":{"call":{"const":"formatDate"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicValue"},"format":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"}},"required":["format","value"],"unevaluatedProperties":false}},"required":["call","args"]},"pluralize":{"type":"object","returnType":"string","properties":{"call":{"const":"pluralize"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicNumber"},"zero":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"one":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"two":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"few":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"many":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"},"other":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicString"}},"required":["value","other"],"unevaluatedProperties":false}},"required":["call","args"]},"openUrl":{"type":"object","returnType":"void","requiresUserActivation":true,"properties":{"call":{"const":"openUrl"},"args":{"type":"object","properties":{"url":{"oneOf":[{"type":"string","format":"uri"},{"${'$'}ref":"common_types.json#/${'$'}defs/DataBinding"},{"${'$'}ref":"common_types.json#/${'$'}defs/FunctionCall"}]}},"required":["url"],"unevaluatedProperties":false}},"required":["call","args"]},"and":{"type":"object","returnType":"boolean","properties":{"call":{"const":"and"},"args":{"type":"object","properties":{"values":{"type":"array","items":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicBoolean"},"minItems":2}},"required":["values"],"unevaluatedProperties":false}},"required":["call","args"]},"or":{"type":"object","returnType":"boolean","properties":{"call":{"const":"or"},"args":{"type":"object","properties":{"values":{"type":"array","items":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicBoolean"},"minItems":2}},"required":["values"],"unevaluatedProperties":false}},"required":["call","args"]},"not":{"type":"object","returnType":"boolean","properties":{"call":{"const":"not"},"args":{"type":"object","properties":{"value":{"${'$'}ref":"common_types.json#/${'$'}defs/DynamicBoolean"}},"required":["value"],"unevaluatedProperties":false}},"required":["call","args"]}},"${'$'}defs":{"anyComponent":{"oneOf":[{"${'$'}ref":"#/components/Text"},{"${'$'}ref":"#/components/Image"},{"${'$'}ref":"#/components/Icon"},{"${'$'}ref":"#/components/Video"},{"${'$'}ref":"#/components/AudioPlayer"},{"${'$'}ref":"#/components/Row"},{"${'$'}ref":"#/components/Column"},{"${'$'}ref":"#/components/List"},{"${'$'}ref":"#/components/Card"},{"${'$'}ref":"#/components/Tabs"},{"${'$'}ref":"#/components/Modal"},{"${'$'}ref":"#/components/Divider"},{"${'$'}ref":"#/components/Button"},{"${'$'}ref":"#/components/TextField"},{"${'$'}ref":"#/components/CheckBox"},{"${'$'}ref":"#/components/ChoicePicker"},{"${'$'}ref":"#/components/Slider"},{"${'$'}ref":"#/components/DateTimeInput"}],"discriminator":{"propertyName":"component"}},"anyFunction":{"oneOf":[{"${'$'}ref":"#/functions/required"},{"${'$'}ref":"#/functions/regex"},{"${'$'}ref":"#/functions/length"},{"${'$'}ref":"#/functions/numeric"},{"${'$'}ref":"#/functions/email"},{"${'$'}ref":"#/functions/formatString"},{"${'$'}ref":"#/functions/formatNumber"},{"${'$'}ref":"#/functions/formatCurrency"},{"${'$'}ref":"#/functions/formatDate"},{"${'$'}ref":"#/functions/pluralize"},{"${'$'}ref":"#/functions/openUrl"},{"${'$'}ref":"#/functions/and"},{"${'$'}ref":"#/functions/or"},{"${'$'}ref":"#/functions/not"}]}}}""")
    val basicTool = ShowUiTool(listOf(basicCatalog))
}

val ShowUiToolTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ShowUiToolTestFixture() } asContextForEach {
        test("kinuvo catalog components", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val basic = A2uiJson.lenient.decodeFromJsonElement(CatalogDefinition.serializer(), ProtocolJson.encodeToJsonElement(UiCatalog.serializer(), basicCatalog))
                    val definition = surfaceCatalog(basic)
                    val catalog = ProtocolJson.decodeFromJsonElement(UiCatalog.serializer(), A2uiJson.strict.encodeToJsonElement(CatalogDefinition.serializer(), definition))
                    val tool = ShowUiTool(listOf(basicCatalog, catalog))
                    val components = """[
                        {"id":"root","component":"Column","children":["badge","space","item","table","transition"]},
                        {"id":"badge","component":"Badge","label":"Ready"},
                        {"id":"space","component":"Spacer","minSize":12},
                        {"id":"item","component":"ListItem","title":"Item","leading":"badge","trailing":"button"},
                        {"id":"transition","component":"Transition","child":"badge"},
                        {"id":"table","component":"Table","children":{"componentId":"row","path":"/rows"}},
                        {"id":"row","component":"TableRow","children":["cell"]},
                        {"id":"cell","component":"TableCell","children":["button"]},
                        {"id":"button","component":"Button","child":"label","action":{"event":{"name":"choose"}}},
                        {"id":"label","component":"Text","text":"Choose"}]
                    """
                    val message = """{"createSurface":{"surfaceId":"table","catalogId":"${catalog.catalogId}","components":$components,"dataModel":{"rows":[{},{}]}}}"""
                    assertEquals("Shown to the user.", tool.execute(args(message)))
                    for ((name, required) in mapOf("Badge" to "label", "ListItem" to "title", "Table" to "children", "TableRow" to "children", "TableCell" to "children", "Transition" to "child")) {
                        val invalid = """{"createSurface":{"surfaceId":"bad","catalogId":"${catalog.catalogId}","components":[{"id":"root","component":"$name"}]}}"""
                        val error = assertFailsWith<IllegalArgumentException> { tool.execute(args(invalid)) }.message.orEmpty()
                        assertTrue("Component 'root' ($name)" in error, error)
                        assertTrue(required in error, error)
                    }
                }
            }
        }

        test("valid surface", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertEquals("Shown to the user.", tool.execute(args(create())))
                }
            }
        }

        test("invalid surfaces", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertFails { tool.execute(args(create(component = "Unknown"))) }
                    assertFails { tool.execute(args(create(id = "other"))) }
                    assertFails { tool.execute(args("""{"updateComponents":{"surfaceId":"form","components":[]}}""")) }
                    assertFails { tool.execute(args("42")) }
                }
            }
        }

        test("catalog round trip preserves definitions") {
            with(it) {
                val definition = A2uiJson.strict.decodeFromJsonElement(CatalogDefinition.serializer(),
                    ProtocolJson.encodeToJsonElement(UiCatalog.serializer(), catalog))
                val roundTrip = ProtocolJson.decodeFromJsonElement(UiCatalog.serializer(),
                    A2uiJson.strict.encodeToJsonElement(CatalogDefinition.serializer(), definition))
                assertEquals(catalog, roundTrip)
                assertEquals(catalog.defs, definition.schemaKeywords["${'$'}defs"])
            }
        }

        test("session attempt1", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val payload = ProtocolJson.parseToJsonElement("""{"messages":[{"version":"v1.0","createSurface":{"surfaceId":"trip-planner","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json","components":[{"id":"root","component":"Card","child":"form"},{"id":"form","component":"Column","children":["title","destination","dates","travellers","flexible","style","submit"]},{"id":"title","component":"Text","text":"Plan a short trip","weight":2},{"id":"destination","component":"TextField","label":"Destination","value":{"path":"/trip/destination"},"placeholder":"Where would you like to go?","checks":[{"call":"required","args":{"value":{"path":"/trip/destination"}},"message":"Enter a destination"}]},{"id":"dates","component":"Row","children":["startDate","endDate"]},{"id":"startDate","component":"DateTimeInput","label":"Start date","value":{"path":"/trip/startDate"},"enableDate":true},{"id":"endDate","component":"DateTimeInput","label":"End date","value":{"path":"/trip/endDate"},"enableDate":true},{"id":"travellers","component":"Slider","label":"Number of travellers","min":1,"max":8,"steps":7,"value":{"path":"/trip/travellers"}},{"id":"flexible","component":"CheckBox","label":"Flexible dates","value":{"path":"/trip/flexibleDates"}},{"id":"style","component":"ChoicePicker","label":"Travel style","variant":"mutuallyExclusive","displayStyle":"chips","options":[{"label":"Relaxed","value":"relaxed"},{"label":"Adventure","value":"adventure"},{"label":"Culture","value":"culture"}],"value":{"path":"/trip/travelStyle"}},{"id":"submit","component":"Button","variant":"primary","child":"submitLabel","action":{"event":{"name":"submitTripPlan","context":{"destination":{"path":"/trip/destination"},"startDate":{"path":"/trip/startDate"},"endDate":{"path":"/trip/endDate"},"travellers":{"path":"/trip/travellers"},"flexibleDates":{"path":"/trip/flexibleDates"},"travelStyle":{"path":"/trip/travelStyle"}}}}},{"id":"submitLabel","component":"Text","text":"Submit"}],"dataModel":{"trip":{"destination":"","startDate":"","endDate":"","travellers":2,"flexibleDates":false,"travelStyle":["relaxed"]}}}}]}""").jsonObject
                    val error = assertFailsWith<IllegalArgumentException> { basicTool.execute(payload) }.message.orEmpty()
                    println("SESSION_ATTEMPT_1=$error")
                    assertTrue("Component 'destination' (TextField):" in error, error)
                    assertTrue("checks" in error, error)
                    assertFalse("/createSurface:" in error, error)
                    assertFalse("/updateComponents:" in error, error)
                    assertTrue("`condition` is required" in error, error)
                    assertFalse("Component 'title'" in error, error)
                }
            }
        }

        test("session attempt2", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val payload = ProtocolJson.parseToJsonElement("""{"messages":[{"version":"v1.0","createSurface":{"surfaceId":"trip-planner","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json"}},{"version":"v1.0","updateComponents":{"surfaceId":"trip-planner","components":[{"id":"root","component":"Card","child":"form"},{"id":"form","component":"Column","children":["title","destination","dates","travellers","flexible","style","submit"]},{"id":"title","component":"Text","text":"Plan a short trip","weight":2},{"id":"destination","component":"TextField","label":"Destination","value":{"path":"/trip/destination"},"placeholder":"Where would you like to go?","checks":[{"call":"required","args":{"value":{"path":"/trip/destination"}},"message":"Enter a destination"}]},{"id":"dates","component":"Row","children":["startDate","endDate"]},{"id":"startDate","component":"DateTimeInput","label":"Start date","value":{"path":"/trip/startDate"},"enableDate":true},{"id":"endDate","component":"DateTimeInput","label":"End date","value":{"path":"/trip/endDate"},"enableDate":true},{"id":"travellers","component":"Slider","label":"Number of travellers","min":1,"max":8,"steps":7,"value":{"path":"/trip/travellers"}},{"id":"flexible","component":"CheckBox","label":"Flexible dates","value":{"path":"/trip/flexibleDates"}},{"id":"style","component":"ChoicePicker","label":"Travel style","variant":"mutuallyExclusive","displayStyle":"chips","options":[{"label":"Relaxed","value":"relaxed"},{"label":"Adventure","value":"adventure"},{"label":"Culture","value":"culture"}],"value":{"path":"/trip/travelStyle"}},{"id":"submit","component":"Button","variant":"primary","child":"submitLabel","action":{"event":{"name":"submitTripPlan","context":{"destination":{"path":"/trip/destination"},"startDate":{"path":"/trip/startDate"},"endDate":{"path":"/trip/endDate"},"travellers":{"path":"/trip/travellers"},"flexibleDates":{"path":"/trip/flexibleDates"},"travelStyle":{"path":"/trip/travelStyle"}}}}},{"id":"submitLabel","component":"Text","text":"Submit"}]}},{"version":"v1.0","updateDataModel":{"surfaceId":"trip-planner","path":"/","value":{"trip":{"destination":"","startDate":"","endDate":"","travellers":2,"flexibleDates":false,"travelStyle":["relaxed"]}}}}]}""").jsonObject
                    val error = assertFailsWith<IllegalArgumentException> { basicTool.execute(payload) }.message.orEmpty()
                    println("SESSION_ATTEMPT_2=$error")
                    assertTrue("Component 'destination' (TextField):" in error, error)
                    assertTrue("checks" in error, error)
                    assertFalse("/createSurface:" in error, error)
                    assertFalse("/updateComponents:" in error, error)
                    assertTrue("`condition` is required" in error, error)
                    assertFalse("Component 'title'" in error, error)
                }
            }
        }

        test("session attempt5", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val payload = ProtocolJson.parseToJsonElement("""{"messages":[{"version":"v1.0","createSurface":{"surfaceId":"trip-planner","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json","root":"root","components":[{"id":"root","component":"Column","children":["destination"]},{"id":"destination","component":"TextField","label":"Destination"}],"dataModel":{}}}]}""").jsonObject
                    val error = assertFailsWith<IllegalArgumentException> { basicTool.execute(payload) }.message.orEmpty()
                    println("SESSION_ATTEMPT_5=$error")
                    assertEquals("Message 0: createSurface has unknown key 'root'", error)
                    assertFalse("ignoreUnknownKeys" in error)
                }
            }
        }

        test("missing catalog id", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val payload = ProtocolJson.parseToJsonElement("""{"messages":[{"createSurface":{"surfaceId":"trip-planner","components":[{"id":"root","component":"Text","text":"Hi"}]}}]}""").jsonObject
                    val error = assertFailsWith<IllegalArgumentException> { basicTool.execute(payload) }.message.orEmpty()
                    assertTrue(error.startsWith("Message 0: createSurface needs a catalogId"), error)
                }
            }
        }

        test("session attempt6", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val payload = ProtocolJson.parseToJsonElement("""{"messages":[{"version":"v1.0","createSurface":{"surfaceId":"trip-planner","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json","components":[{"id":"root","component":"Card","child":"form"},{"id":"form","component":"Column","children":["title","destination","dates","travellers","flexible","style","submit"]},{"id":"title","component":"Text","text":"Plan a short trip"},{"id":"destination","component":"TextField","label":"Destination","value":{"path":"/trip/destination"},"placeholder":"Where would you like to go?"},{"id":"dates","component":"Row","children":["startDate","endDate"]},{"id":"startDate","component":"DateTimeInput","label":"Start date","value":{"path":"/trip/startDate"},"enableDate":true},{"id":"endDate","component":"DateTimeInput","label":"End date","value":{"path":"/trip/endDate"},"enableDate":true},{"id":"travellers","component":"Slider","label":"Number of travellers","min":1,"max":8,"steps":7,"value":{"path":"/trip/travellers"}},{"id":"flexible","component":"CheckBox","label":"Flexible dates","value":{"path":"/trip/flexibleDates"}},{"id":"style","component":"ChoicePicker","label":"Travel style","variant":"mutuallyExclusive","displayStyle":"chips","options":[{"label":"Relaxed","value":"relaxed"},{"label":"Adventure","value":"adventure"},{"label":"Culture","value":"culture"}],"value":{"path":"/trip/travelStyle"}},{"id":"submit","component":"Button","variant":"primary","child":"submitLabel","action":{"event":{"name":"submitTripPlan","context":{"destination":{"path":"/trip/destination"},"startDate":{"path":"/trip/startDate"},"endDate":{"path":"/trip/endDate"},"travellers":{"path":"/trip/travellers"},"flexibleDates":{"path":"/trip/flexibleDates"},"travelStyle":{"path":"/trip/travelStyle"}}}}},{"id":"submitLabel","component":"Text","text":"Submit"}],"dataModel":{"trip":{"destination":"","startDate":"","endDate":"","travellers":2,"flexibleDates":false,"travelStyle":["relaxed"]}}}}]}""").jsonObject
                    assertEquals("Shown to the user.", basicTool.execute(payload))
                }
            }
        }

        test("accepts weight and condition checks", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val payload = args("""{"createSurface":{"surfaceId":"form","catalogId":"https://a2ui.org/specification/v1_0/catalogs/basic/catalog.json",
                        "components":[{"id":"root","component":"Column","children":["title","destination"]},
                        {"id":"title","component":"Text","text":"Trip","weight":2},
                        {"id":"destination","component":"TextField","label":"Destination","checks":[
                            {"condition":{"call":"required","args":{"value":{"path":"/destination"}}},"message":"Enter a destination"}]}]}}""")
                    assertEquals("Shown to the user.", basicTool.execute(payload))
                }
            }
        }
    }
}
