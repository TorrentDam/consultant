package consultant.mcp

import consultant.sonarr.{SeriesState, SonarrClient, SonarrConfig}
import chimp.client.McpClient
import chimp.client.transport.ClientHttpTransport
import chimp.protocol.{Implementation, ToolContent}
import io.circe.Json
import io.circe.syntax.*
import munit.FunSuite
import ox.supervised
import sttp.client4.{DefaultSyncBackend, UriContext}
import sttp.client4.testing.{ResponseStub, SyncBackendStub}
import sttp.model.Uri
import sttp.shared.Identity
import sttp.tapir.server.netty.sync.NettySyncServer

class SonarrMcpServerSpec extends FunSuite:
  private val config = SonarrConfig(Uri.unsafeParse("http://localhost:8989"), "test-key")

  // Shapes mirroring the real Sonarr v3 API (see SeriesController / SeriesLookupController)
  private val termSearchJson =
    """[{"id": 1, "title": "Dune: Prophecy", "tvdbId": 458401, "year": 2024, "overview": "o",
      | "status": "continuing", "monitored": true, "episodeFileCount": 6, "episodeCount": 10,
      | "qualityProfileId": 1, "path": "/tv/dune-prophecy", "added": "2024-01-01"}]""".stripMargin

  private val libraryJson =
    """[{"id": 1, "title": "Dune: Prophecy", "tvdbId": 458401, "year": 2024, "overview": "o",
      | "status": "continuing", "monitored": true, "episodeFileCount": 6, "episodeCount": 10,
      | "qualityProfileId": 1, "path": "/tv/dune-prophecy", "added": "2024-01-01"}]""".stripMargin

  private val emptyLibraryJson = "[]"

  private val tvdbLookupJson =
    """[{"id": 0, "title": "Dune: Prophecy", "tvdbId": 458401, "year": 2024, "overview": "o",
      | "status": "continuing", "monitored": false, "episodeFileCount": 0, "episodeCount": 10,
      | "qualityProfileId": 0, "path": null, "added": null}]""".stripMargin

  private val qualityProfilesJson = """[{"id": 1, "name": "HD"}]"""
  private val rootFoldersJson = """[{"id": 1, "path": "/tv"}]"""

  private val addedSeriesJson =
    """{"id": 2, "title": "Dune: Prophecy", "tvdbId": 458401, "year": 2024, "status": "continuing",
      | "monitored": true, "episodeFileCount": 0, "episodeCount": 10,
      | "qualityProfileId": 1, "path": "/tv/dune-prophecy"}""".stripMargin

  private def sonarrBackend(
      termSearch: String = termSearchJson,
      library: String = libraryJson
  ): SyncBackendStub =
    SyncBackendStub.whenRequestMatchesPartial { case r =>
      val path = r.uri.path.toList
      if r.method.method == "GET" && path.endsWith(List("series", "lookup")) then
        if r.uri.params.toString.contains("tvdb:") then ResponseStub.adjust(tvdbLookupJson)
        else ResponseStub.adjust(termSearch)
      else if r.method.method == "GET" && path.endsWith(List("qualityprofile")) then
        ResponseStub.adjust(qualityProfilesJson)
      else if r.method.method == "GET" && path.endsWith(List("rootfolder")) then ResponseStub.adjust(rootFoldersJson)
      else if r.method.method == "GET" && path.endsWith(List("series")) then ResponseStub.adjust(library)
      else if r.method.method == "DELETE" then ResponseStub.adjust("")
      else if r.method.method == "POST" then ResponseStub.adjust(addedSeriesJson)
      else throw IllegalArgumentException(s"unstubbed: $path")
    }

  private def withServer(sonarrBackend: SyncBackendStub)(test: McpClient[Identity] => Unit): Unit =
    supervised:
      val sonarrClient = SonarrClient(config, sonarrBackend)
      val binding =
        NettySyncServer().port(0).addEndpoint(SonarrMcpServer.endpoint(sonarrClient, List("sonarr-mcp"))).start()
      try
        val backend = DefaultSyncBackend()
        try
          val transport =
            ClientHttpTransport[Identity](backend, uri"http://localhost:${binding.port}/sonarr-mcp")
          try test(McpClient(transport, Implementation("sonarr-mcp-test", "0.0.1")))
          finally transport.close()
        finally backend.close()
      finally binding.stop()

  private def textOf(result: chimp.protocol.CallToolResult): String =
    result.content.collect { case ToolContent.Text(_, text) => text }.mkString("\n")

  test("the server lists the search, add, get and delete tools") {
    withServer(sonarrBackend()) { client =>
      val tools = client.listTools()
      assertEquals(tools.tools.map(_.name).toSet, Set("search", "add", "get", "delete"))
    }
  }

  test("search returns matching series and their library state") {
    withServer(sonarrBackend()) { client =>
      val result = client.callTool("search", Json.obj("query" -> "dune".asJson))
      assert(!result.isError)
      assert(textOf(result).contains("Dune: Prophecy"))
      assert(textOf(result).contains("downloaded"))
    }
  }

  test("get returns the series' state in Sonarr") {
    withServer(sonarrBackend()) { client =>
      val result = client.callTool("get", Json.obj("tvdbId" -> 458401.asJson))
      assert(!result.isError)
      assert(textOf(result).contains("in the Sonarr library"))
      assert(textOf(result).contains("monitored=true"))
    }
  }

  test("get reports a series that is not in the library") {
    withServer(sonarrBackend(library = emptyLibraryJson)) { client =>
      val result = client.callTool("get", Json.obj("tvdbId" -> 458401.asJson))
      assert(!result.isError)
      assert(textOf(result).contains("not in the Sonarr library"))
    }
  }

  test("add adds the series to Sonarr") {
    withServer(sonarrBackend(library = emptyLibraryJson)) { client =>
      val result = client.callTool("add", Json.obj("tvdbId" -> 458401.asJson, "monitored" -> true.asJson))
      assert(!result.isError)
      assert(textOf(result).contains("Added Dune: Prophecy"))
    }
  }

  test("delete removes the series from Sonarr, including its files") {
    withServer(sonarrBackend()) { client =>
      val result = client.callTool("delete", Json.obj("tvdbId" -> 458401.asJson))
      assert(!result.isError)
      assert(textOf(result).contains("Deleted Dune: Prophecy"))
      assert(textOf(result).contains("including its files"))
    }
  }

  test("delete reports a series that is not in the library") {
    withServer(sonarrBackend(library = emptyLibraryJson)) { client =>
      val result = client.callTool("delete", Json.obj("tvdbId" -> 458401.asJson))
      assert(result.isError)
      assert(textOf(result).contains("not in the Sonarr library"))
    }
  }
