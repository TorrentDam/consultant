package consultant.sonarr

import io.circe.{Decoder, Json}
import io.circe.derivation.{Configuration, ConfiguredCodec}
import io.circe.parser
import io.circe.syntax.*
import org.slf4j.{Logger, LoggerFactory}
import sttp.client4.{Request, SyncBackend, asString, basicRequest}
import sttp.model.{MediaType, Uri}

/** A TV series as returned by Sonarr's v3 API. Fields that Sonarr emits as non-nullable ints with
  * sentinel defaults (0) or that may be absent (episodeFileCount on lookup results) decode leniently:
  * members with a default are taken from it when the field is missing from the JSON.
  */
final case class Series(
    id: Option[Long],
    title: String,
    tvdbId: Long,
    year: Option[Int],
    overview: Option[String],
    status: Option[String],
    monitored: Boolean,
    episodeFileCount: Int = 0,
    episodeCount: Option[Int],
    qualityProfileId: Option[Long],
    path: Option[String],
    added: Option[String]
) derives ConfiguredCodec:
  def isInLibrary: Boolean = id.exists(_ > 0)
  def hasFiles: Boolean = episodeFileCount > 0

object Series:
  given Configuration = Configuration.default.withDefaults
  given sttp.tapir.Schema[Series] = sttp.tapir.Schema.derived[Series]

/** The state of a series in Sonarr, as reported by the `get` tool. */
enum SeriesState:
  case InLibrary(series: Series)
  case NotInLibrary

/** Errors that the Sonarr client surfaces to the MCP tool layer. */
enum SonarrError:
  case NotFound(what: String)
  case RequestFailed(status: Int, body: String)
  case InvalidResponse(detail: String)

/** Which Sonarr instance to talk to. */
final case class SonarrConfig(
    baseUrl: Uri,
    apiKey: String
)

/** Minimal synchronous Sonarr v3 API client used by the MCP tools. */
final class SonarrClient(config: SonarrConfig, backend: SyncBackend):
  private val logger: Logger = LoggerFactory.getLogger("consultant.sonarr")
  private val XApiKeyHeader = "X-Api-Key"

  private def sendJson[A: Decoder](request: Request[Either[String, String]]): Either[SonarrError, A] =
    request.send(backend) match
      case response if response.code.isSuccess =>
        response.body match
          case Right(body) =>
            parser.decode[A](body).left.map { e =>
              logger.warn(s"Sonarr returned invalid JSON for ${request.method} ${request.uri.path}: ${e.getMessage}")
              SonarrError.InvalidResponse(e.getMessage)
            }
          case Left(error) => Left(SonarrError.RequestFailed(response.code.code, error))
      case response =>
        logger.warn(s"Sonarr request failed: ${request.method} ${request.uri.path} -> ${response.code.code}")
        Left(SonarrError.RequestFailed(response.code.code, s"${response.body.merge}"))

  private def getJson[A: Decoder](uri: Uri): Either[SonarrError, A] =
    sendJson[A](
      basicRequest
        .header(XApiKeyHeader, config.apiKey)
        .contentType(MediaType.ApplicationJson)
        .response(asString)
        .get(uri)
    )

  private def postJson[A: Decoder](uri: Uri, body: String): Either[SonarrError, A] =
    sendJson[A](
      basicRequest
        .header(XApiKeyHeader, config.apiKey)
        .contentType(MediaType.ApplicationJson)
        .response(asString)
        .post(uri)
        .body(body)
    )

  /** `search`: looks up series by title via `GET /api/v3/series/lookup?term=...`. */
  def search(term: String): Either[SonarrError, List[Series]] =
    logger.debug(s"searching Sonarr for '$term'")
    getJson[List[Series]](lookupUri.param("term", term))

  /** `add`: adds a series (identified by TVDB id) to Sonarr via `POST /api/v3/series`. Resolves the
    * quality profile and root folder from the instance defaults when not given, as Sonarr's
    * PostValidator requires both.
    */
  def add(
      tvdbId: Long,
      monitored: Boolean = true,
      qualityProfileId: Option[Long] = None,
      rootFolderPath: Option[String] = None
  ): Either[SonarrError, Series] =
    logger.info(s"adding series with TVDB id $tvdbId to Sonarr (monitored=$monitored)")
    lookupByTvdb(tvdbId).flatMap { series =>
      // Sonarr emits qualityProfileId=0 on lookup results (no profile assigned); treat as unset.
      val effectiveProfile = qualityProfileId.orElse(series.qualityProfileId).filter(_ > 0)
      resolveQualityProfileId(effectiveProfile).flatMap { qProfileId =>
        resolveRootFolderPath(rootFolderPath).flatMap { rootFolder =>
          val body = Json
            .obj(
              "tvdbId" -> tvdbId.asJson,
              "title" -> series.title.asJson,
              "year" -> series.year.map(_.asJson).getOrElse(Json.Null),
              "monitored" -> monitored.asJson,
              "qualityProfileId" -> qProfileId.asJson,
              "rootFolderPath" -> rootFolder.asJson,
              "seasonFolder" -> true.asJson,
              "addOptions" -> Json.obj(
                "monitor" -> (if monitored then "all" else "none").asJson,
                "searchForMissingEpisodes" -> monitored.asJson
              )
            )
            .dropNullValues
          postJson[Series](config.baseUrl.addPath("api", "v3", "series"), body.toString())
        }
      }
    }

  /** `get`: returns the series' state in Sonarr via `GET /api/v3/series?tvdbId=...` — the series is
    * returned only when it is in the library, with its downloaded/monitored state.
    */
  def get(tvdbId: Long): Either[SonarrError, SeriesState] =
    logger.debug(s"checking Sonarr state for TVDB id $tvdbId")
    getJson[List[Series]](seriesUri.param("tvdbId", tvdbId.toString)).map {
      case series :: _ => SeriesState.InLibrary(series)
      case Nil         => SeriesState.NotInLibrary
    }

  /** `delete`: removes a series (identified by TVDB id) from the Sonarr library via
    * `DELETE /api/v3/series/{id}?deleteFiles=...`, always passing the `deleteFiles` parameter
    * (which also removes the series' files from disk when true). The series must already be
    * in the library.
    */
  def delete(tvdbId: Long, deleteFiles: Boolean): Either[SonarrError, Series] =
    logger.info(s"deleting series with TVDB id $tvdbId from Sonarr (deleteFiles=$deleteFiles)")
    get(tvdbId).flatMap {
      case SeriesState.InLibrary(series) =>
        series.id.filter(_ > 0) match
          case Some(id) =>
            sendEmpty(
              basicRequest
                .header(XApiKeyHeader, config.apiKey)
                .response(asString)
                .delete(seriesUri.addPath(id.toString).param("deleteFiles", deleteFiles.toString))
            ).map(_ => series)
          case None => Left(SonarrError.NotFound(s"series with TVDB id $tvdbId has no Sonarr id"))
      case SeriesState.NotInLibrary =>
        Left(SonarrError.NotFound(s"series with TVDB id $tvdbId is not in the Sonarr library"))
    }

  private def sendEmpty(request: Request[Either[String, String]]): Either[SonarrError, Unit] =
    request.send(backend) match
      case response if response.code.isSuccess => Right(())
      case response =>
        logger.warn(s"Sonarr request failed: ${request.method} ${request.uri.path} -> ${response.code.code}")
        Left(SonarrError.RequestFailed(response.code.code, s"${response.body.merge}"))

  private def seriesUri: Uri = config.baseUrl.addPath("api", "v3", "series")

  private def lookupUri: Uri = seriesUri.addPath("lookup")

  /** TVDB metadata lookup: `GET /api/v3/series/lookup?term=tvdb:{tvdbId}`, returns an array;
    * we take the first result.
    */
  private def lookupByTvdb(tvdbId: Long): Either[SonarrError, Series] =
    getJson[List[Series]](lookupUri.param("term", s"tvdb:$tvdbId")).flatMap {
      case series :: _ => Right(series)
      case Nil         => Left(SonarrError.NotFound(s"no series found for TVDB id $tvdbId"))
    }

  private def resolveQualityProfileId(givenId: Option[Long]): Either[SonarrError, Long] =
    givenId match
      case Some(id) => Right(id)
      case None =>
        getJson[List[Json]](config.baseUrl.addPath("api", "v3", "qualityprofile")).flatMap { profiles =>
          profiles.headOption
            .flatMap(_.asObject.flatMap(_.apply("id")).flatMap(_.as[Long].toOption))
            .toRight(SonarrError.NotFound("no quality profile configured in Sonarr"))
        }

  private def resolveRootFolderPath(givenPath: Option[String]): Either[SonarrError, String] =
    givenPath match
      case Some(path) => Right(path)
      case None =>
        getJson[List[Json]](config.baseUrl.addPath("api", "v3", "rootfolder")).flatMap { folders =>
          folders.headOption
            .flatMap(_.asObject.flatMap(_.apply("path")).flatMap(_.as[String].toOption))
            .toRight(SonarrError.NotFound("no root folder configured in Sonarr"))
        }
