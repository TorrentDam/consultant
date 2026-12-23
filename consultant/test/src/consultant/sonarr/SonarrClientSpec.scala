package consultant.sonarr

import io.circe.Json
import munit.FunSuite
import sttp.client4.testing.{ResponseStub, SyncBackendStub}
import sttp.model.{StatusCode, Uri}

class SonarrClientSpec extends FunSuite:
  private val config = SonarrConfig(Uri.unsafeParse("http://localhost:8989"), "test-key")

  private val inLibraryJson =
    """[{"id": 1, "title": "Dune: Prophecy", "tvdbId": 458401, "year": 2024, "overview": "o",
      | "status": "continuing", "monitored": true, "episodeFileCount": 6, "episodeCount": 10,
      | "qualityProfileId": 1, "path": "/tv/dune-prophecy", "added": "2024-01-01"}]""".stripMargin

  // Shape returned by GET /api/v3/series/lookup?term=tvdb:...: a single SeriesResource with id 0 (not in library)
  private val tvdbLookupJson =
    """[{"id": 0, "title": "Dune: Prophecy", "tvdbId": 458401, "year": 2024, "overview": "o",
      | "status": "continuing", "monitored": false, "episodeFileCount": 0, "episodeCount": 10,
      | "qualityProfileId": 0, "path": null, "added": null}]""".stripMargin

  // Shape returned by GET /api/v3/series/lookup?term=...: no episodeFileCount on results not in the library
  private val termLookupJson =
    """[{"id": 0, "title": "Dune: Prophecy", "tvdbId": 458401, "year": 2024, "overview": "o",
      | "status": "continuing", "monitored": false, "episodeCount": 10,
      | "qualityProfileId": 0, "path": null, "added": null}]""".stripMargin

  private val qualityProfilesJson =
    """[{"id": 1, "name": "HD"}, {"id": 2, "name": "UHD"}]"""

  private val rootFoldersJson =
    """[{"id": 1, "path": "/tv"}]"""

  private val addedSeriesJson =
    """{"id": 2, "title": "Dune: Prophecy", "tvdbId": 458401, "year": 2024, "status": "continuing",
      | "monitored": true, "episodeFileCount": 0, "episodeCount": 10,
      | "qualityProfileId": 1, "path": "/tv/dune-prophecy"}""".stripMargin

  /** A stub mirroring the real Sonarr v3 routes, recording every request it serves. */
  private class SonarrStub(
      termSearch: String = inLibraryJson,
      tvdbLookup: String = tvdbLookupJson,
      library: String = inLibraryJson,
      post: String = addedSeriesJson,
      rootFolders: String = rootFoldersJson
  ):
    val requests = scala.collection.mutable.ListBuffer.empty[String]

    private def respondTo(r: sttp.client4.GenericRequest[?, ?]): (String, String) =
      val path = r.uri.path.toList
      val call = s"${r.method.method} /${path.mkString("/")}"
      if r.method.method == "GET" && path.endsWith(List("series", "lookup")) then
        (s"$call ${r.uri.params}", if r.uri.params.toString.contains("tvdb:") then tvdbLookup else termSearch)
      else if r.method.method == "GET" && path.endsWith(List("qualityprofile")) then (call, qualityProfilesJson)
      else if r.method.method == "GET" && path.endsWith(List("rootfolder")) then (call, rootFolders)
      else if r.method.method == "GET" && path.endsWith(List("series")) then
        (s"$call ${r.uri.params}", library)
      else if r.method.method == "DELETE" then (s"$call ${r.uri.params}", "")
      else if r.method.method == "POST" then (s"$call ${r.body.show}", post)
      else throw IllegalArgumentException(s"unstubbed: $call")

    val backend = SyncBackendStub.whenRequestMatchesPartial { case r =>
      val (call, body) = respondTo(r)
      requests.addOne(call)
      ResponseStub.adjust(body)
    }

    def calls: List[String] = requests.toList

  test("search returns series from the term lookup endpoint") {
    val stub = SonarrStub()
    val client = SonarrClient(config, stub.backend)
    val result = client.search("dune")
    assertEquals(result.map(_.size), Right(1))
    assertEquals(result.map(_.head.title), Right("Dune: Prophecy"))
    assertEquals(result.map(_.head.isInLibrary), Right(true))
    assert(stub.calls.exists(_.startsWith("GET /api/v3/series/lookup term=dune")))
  }

  test("search decodes term lookup results that omit episodeFileCount") {
    val stub = SonarrStub(termSearch = termLookupJson)
    val client = SonarrClient(config, stub.backend)
    val result = client.search("dune")
    assertEquals(result.map(_.size), Right(1))
    assertEquals(result.map(_.head.episodeFileCount), Right(0))
    assertEquals(result.map(_.head.hasFiles), Right(false))
    assertEquals(result.map(_.head.isInLibrary), Right(false))
  }

  test("get queries the Sonarr library and reports InLibrary with downloaded state") {
    val stub = SonarrStub()
    val client = SonarrClient(config, stub.backend)
    val result = client.get(458401)
    assert(result.exists(_.isInstanceOf[SeriesState.InLibrary]))
    assert(stub.calls.exists(_.contains("tvdbId=458401")))
  }

  test("get reports NotInLibrary when the Sonarr library query returns an empty list") {
    val stub = SonarrStub(library = "[]")
    val client = SonarrClient(config, stub.backend)
    assertEquals(client.get(458401), Right(SeriesState.NotInLibrary))
  }

  test("add looks up TVDB metadata, resolves quality profile and root folder, and starts a search") {
    val stub = SonarrStub()
    val client = SonarrClient(config, stub.backend)
    val result = client.add(458401)
    assertEquals(result.map(_.title), Right("Dune: Prophecy"))
    assert(result.exists(_.isInLibrary))
    assert(stub.calls.exists(call => call.startsWith("GET /api/v3/series/lookup") && call.contains("tvdb:458401")))
    assert(stub.calls.exists(_.startsWith("GET /api/v3/qualityprofile")), s"calls: ${stub.calls}")
    assert(stub.calls.exists(_.startsWith("GET /api/v3/rootfolder")))
    stub.calls.find(_.startsWith("POST /api/v3/series ")).foreach { post =>
      val json = post.substring(post.indexOf("{"))
      val body = io.circe.parser.parse(json).fold(e => Json.Null, identity)
      def field(name: String) = body.hcursor.downField(name)
      assertEquals(field("monitored").as[Boolean], Right(true), s"monitored must default to true: $post")
      assertEquals(
        field("addOptions").downField("searchForMissingEpisodes").as[Boolean],
        Right(true),
        s"Sonarr must start searching: $post"
      )
      assertEquals(
        field("addOptions").downField("monitor").as[String],
        Right("all"),
        s"Sonarr must monitor all seasons: $post"
      )
      assertEquals(field("qualityProfileId").as[Long], Right(1L), s"required by Sonarr PostValidator: $post")
      assertEquals(field("rootFolderPath").as[String], Right("/tv"), s"required by Sonarr PostValidator: $post")
      assertEquals(field("tvdbId").as[Long], Right(458401L))
      assertEquals(field("seasonFolder").as[Boolean], Right(true))
    }
  }

  test("add with monitored=false sets monitor=none and skips search") {
    val stub = SonarrStub()
    val client = SonarrClient(config, stub.backend)
    val result = client.add(458401, monitored = false)
    assert(result.isRight)
    stub.calls.find(_.startsWith("POST /api/v3/series ")).foreach { post =>
      val json = post.substring(post.indexOf("{"))
      val body = io.circe.parser.parse(json).fold(e => Json.Null, identity)
      def field(name: String) = body.hcursor.downField(name)
      assertEquals(field("monitored").as[Boolean], Right(false))
      assertEquals(field("addOptions").downField("monitor").as[String], Right("none"))
      assertEquals(field("addOptions").downField("searchForMissingEpisodes").as[Boolean], Right(false))
    }
  }

  test("delete removes a series from the library by its Sonarr id, keeping files when asked") {
    val stub = SonarrStub()
    val client = SonarrClient(config, stub.backend)
    val result = client.delete(458401, deleteFiles = false)
    assertEquals(result.map(_.title), Right("Dune: Prophecy"))
    assert(stub.calls.exists(_.startsWith("DELETE /api/v3/series/1 deleteFiles=false")), s"calls: ${stub.calls}")
  }

  test("delete can also remove the series' files from disk") {
    val stub = SonarrStub()
    val client = SonarrClient(config, stub.backend)
    val result = client.delete(458401, deleteFiles = true)
    assertEquals(result.map(_.title), Right("Dune: Prophecy"))
    assert(stub.calls.exists(_.startsWith("DELETE /api/v3/series/1 deleteFiles=true")), s"calls: ${stub.calls}")
  }

  test("delete reports NotFound when the series is not in the library") {
    val stub = SonarrStub(library = "[]")
    val client = SonarrClient(config, stub.backend)
    assert(client.delete(458401, deleteFiles = true).left.exists(_.isInstanceOf[SonarrError.NotFound]))
    assert(!stub.calls.exists(_.startsWith("DELETE")))
  }

  test("search surfaces HTTP errors as RequestFailed") {
    val backend = SyncBackendStub.whenAnyRequest.thenRespondWithCode(StatusCode.Unauthorized)
    val client = SonarrClient(config, backend)
    assert(client.search("dune").left.exists(_.isInstanceOf[SonarrError.RequestFailed]))
  }

  test("add fails when no root folder is configured") {
    val stub = SonarrStub(rootFolders = "[]")
    val client = SonarrClient(config, stub.backend)
    assert(client.add(458401).left.exists(_.isInstanceOf[SonarrError.NotFound]))
  }

  test("add fails when TVDB lookup returns no results") {
    val stub = SonarrStub(tvdbLookup = "[]")
    val client = SonarrClient(config, stub.backend)
    assert(client.add(458401).left.exists(_.isInstanceOf[SonarrError.NotFound]))
  }
