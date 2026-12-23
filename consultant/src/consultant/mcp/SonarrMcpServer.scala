package consultant.mcp

import consultant.sonarr.*
import chimp.server.*
import io.circe.Codec
import io.circe.generic.semiauto.*
import org.slf4j.{Logger, LoggerFactory}
import sttp.tapir.*
import sttp.tapir.server.netty.sync.NettySyncServer

final case class SonarrSearchInput(query: String) derives Codec, Schema
final case class SonarrAddInput(tvdbId: Long, monitored: Option[Boolean] = None) derives Codec, Schema
final case class SonarrGetInput(tvdbId: Long) derives Codec, Schema
final case class SonarrDeleteInput(tvdbId: Long) derives Codec, Schema

/** Wiring between the Sonarr client and the chimp tool definitions. */
object SonarrMcpServer:
  private val logger: Logger = LoggerFactory.getLogger("consultant.mcp.sonarr")

  private def seriesSummary(series: Series): String =
    val year = series.year.map(y => s" ($y)").getOrElse("")
    val state =
      if series.hasFiles then s"downloaded (${series.episodeFileCount} episodes)"
      else if series.isInLibrary then s"in library${if series.monitored then ", monitored" else ""}"
      else "not in library"
    s"${series.title}$year — TVDB ${series.tvdbId}: $state"

  private def describeSearch(results: List[Series]): String =
    if results.isEmpty then s"No series found."
    else results.map(seriesSummary).mkString("\n")

  private def describeState(state: SeriesState): String = state match
    case SeriesState.InLibrary(series) =>
      val episodes = series.episodeCount.map(c => s", $c episodes total").getOrElse("")
      val downloaded = s"${series.episodeFileCount} downloaded"
      val path = series.path.map(p => s" at $p").getOrElse("")
      val status = series.status.map(s => s", status=$s").getOrElse("")
      s"${series.title} is in the Sonarr library: " +
        s"downloaded=$downloaded, monitored=${series.monitored}$status$episodes$path"
    case SeriesState.NotInLibrary => "The series is not in the Sonarr library."

  /** Creates the chimp MCP server with the `search`, `add`, `get` and `delete` tools. */
  def apply(client: SonarrClient, originCheck: OriginCheck = OriginCheck.localhostOnly): McpServer[sttp.shared.Identity] =
    val search = tool("search")
      .description("Search for a TV series in Sonarr by title. Returns matching series and their library state.")
      .input[SonarrSearchInput]
      .handle: input =>
        logger.info(s"tool 'search' called with query='${input.query}'")
        client.search(input.query) match
          case Right(results) =>
            logger.info(s"tool 'search' returned ${results.size} result(s)")
            ToolResult.text(describeSearch(results))
          case Left(error) =>
            logger.warn(s"tool 'search' failed: $error")
            ToolResult.error(s"Sonarr search failed: $error")

    val add = tool("add")
      .description("Add a TV series to Sonarr by its TVDB id, so that Sonarr starts looking for episodes.")
      .input[SonarrAddInput]
      .handle: input =>
        logger.info(s"tool 'add' called with tvdbId=${input.tvdbId}")
        client.add(input.tvdbId, monitored = input.monitored.getOrElse(true)) match
          case Right(series) =>
            logger.info(s"tool 'add' added '${series.title}' (TVDB ${series.tvdbId})")
            ToolResult.text(s"Added ${series.title} (TVDB ${series.tvdbId}) to Sonarr.")
          case Left(error) =>
            logger.warn(s"tool 'add' failed: $error")
            ToolResult.error(s"Sonarr add failed: $error")

    val get = tool("get")
      .description("Get a TV series' state in Sonarr by its TVDB id: whether it is in the library, downloaded, monitored.")
      .input[SonarrGetInput]
      .handle: input =>
        logger.info(s"tool 'get' called with tvdbId=${input.tvdbId}")
        client.get(input.tvdbId) match
          case Right(state) =>
            logger.debug(s"tool 'get' state: $state")
            ToolResult.text(describeState(state))
          case Left(error) =>
            logger.warn(s"tool 'get' failed: $error")
            ToolResult.error(s"Sonarr get failed: $error")

    val delete = tool("delete")
      .description("Delete a TV series from the Sonarr library by its TVDB id, including its files.")
      .input[SonarrDeleteInput]
      .handle: input =>
        logger.info(s"tool 'delete' called with tvdbId=${input.tvdbId}")
        client.delete(input.tvdbId, deleteFiles = true) match
          case Right(series) =>
            logger.info(s"tool 'delete' removed '${series.title}' (TVDB ${series.tvdbId})")
            ToolResult.text(s"Deleted ${series.title} (TVDB ${series.tvdbId}) from Sonarr, including its files.")
          case Left(error) =>
            logger.warn(s"tool 'delete' failed: $error")
            ToolResult.error(s"Sonarr delete failed: $error")

    McpServer[sttp.shared.Identity](name = "sonarr-mcp", version = "0.1.0")
      .instructions("Tools for searching, adding and inspecting TV series in a Sonarr instance.")
      .withOriginCheck(originCheck)
      .addTools(search, add, get, delete)

  /** The tapir server endpoint exposing the MCP server at the given path, e.g. `List("sonarr-mcp")`. */
  def endpoint(client: SonarrClient, path: List[String], originCheck: OriginCheck = OriginCheck.localhostOnly) =
    apply(client, originCheck).endpoint(path)
