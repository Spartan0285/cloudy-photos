package com.adam.photoframe

/** Offline picker. IDs match each league's game feed (MLB StatsAPI and ESPN NFL). */
internal data class SportsTeam(val id: Int, val name: String, val abbreviation: String, val color: Int) {
    val nflLogo get() = "https://a.espncdn.com/i/teamlogos/nfl/500-dark/${abbreviation.lowercase()}.png"
}

internal object SportsTeams {
    // Bundled rosters are always usable offline. Refresh labels and additions by stable feed ID.
    @Volatile var mlb = listOf(
        SportsTeam(108, "Angels", "LAA", 0xFFBA0021.toInt()),
        SportsTeam(117, "Astros", "HOU", 0xFF002D62.toInt()),
        SportsTeam(133, "Athletics", "ATH", 0xFF003831.toInt()),
        SportsTeam(141, "Blue Jays", "TOR", 0xFF134A8E.toInt()),
        SportsTeam(144, "Braves", "ATL", 0xFF0C2340.toInt()),
        SportsTeam(158, "Brewers", "MIL", 0xFF13294B.toInt()),
        SportsTeam(138, "Cardinals", "STL", 0xFFBE0A14.toInt()),
        SportsTeam(112, "Cubs", "CHC", 0xFF0E3386.toInt()),
        SportsTeam(109, "D-backs", "ARI", 0xFFAA182C.toInt()),
        SportsTeam(119, "Dodgers", "LAD", 0xFF005A9C.toInt()),
        SportsTeam(137, "Giants", "SF", 0xFF000000.toInt()),
        SportsTeam(114, "Guardians", "CLE", 0xFF002B5C.toInt()),
        SportsTeam(136, "Mariners", "SEA", 0xFF005C5C.toInt()),
        SportsTeam(146, "Marlins", "MIA", 0xFF00A3E0.toInt()),
        SportsTeam(121, "Mets", "NYM", 0xFF002D72.toInt()),
        SportsTeam(120, "Nationals", "WSH", 0xFFAB0003.toInt()),
        SportsTeam(110, "Orioles", "BAL", 0xFFDF4601.toInt()),
        SportsTeam(135, "Padres", "SD", 0xFF2F241D.toInt()),
        SportsTeam(143, "Phillies", "PHI", 0xFFE81828.toInt()),
        SportsTeam(134, "Pirates", "PIT", 0xFF000000.toInt()),
        SportsTeam(140, "Rangers", "TEX", 0xFF003278.toInt()),
        SportsTeam(139, "Rays", "TB", 0xFF092C5C.toInt()),
        SportsTeam(111, "Red Sox", "BOS", 0xFF0D2B56.toInt()),
        SportsTeam(113, "Reds", "CIN", 0xFFC6011F.toInt()),
        SportsTeam(115, "Rockies", "COL", 0xFF33006F.toInt()),
        SportsTeam(118, "Royals", "KC", 0xFF004687.toInt()),
        SportsTeam(116, "Tigers", "DET", 0xFF0A2240.toInt()),
        SportsTeam(142, "Twins", "MIN", 0xFF031F40.toInt()),
        SportsTeam(145, "White Sox", "CHW", 0xFF000000.toInt()),
        SportsTeam(147, "Yankees", "NYY", 0xFF132448.toInt()),
    )
        private set
    @Volatile var nfl = listOf(
        SportsTeam(25, "49ers", "SF", 0xFFAA0000.toInt()),
        SportsTeam(3, "Bears", "CHI", 0xFF0B1C3A.toInt()),
        SportsTeam(4, "Bengals", "CIN", 0xFFFB4F14.toInt()),
        SportsTeam(2, "Bills", "BUF", 0xFF00338D.toInt()),
        SportsTeam(7, "Broncos", "DEN", 0xFF0A2343.toInt()),
        SportsTeam(5, "Browns", "CLE", 0xFF472A08.toInt()),
        SportsTeam(27, "Buccaneers", "TB", 0xFFBD1C36.toInt()),
        SportsTeam(22, "Cardinals", "ARI", 0xFFA40227.toInt()),
        SportsTeam(24, "Chargers", "LAC", 0xFF0080C6.toInt()),
        SportsTeam(12, "Chiefs", "KC", 0xFFE31837.toInt()),
        SportsTeam(11, "Colts", "IND", 0xFF003B75.toInt()),
        SportsTeam(28, "Commanders", "WSH", 0xFF5A1414.toInt()),
        SportsTeam(6, "Cowboys", "DAL", 0xFF002A5C.toInt()),
        SportsTeam(15, "Dolphins", "MIA", 0xFF008E97.toInt()),
        SportsTeam(21, "Eagles", "PHI", 0xFF06424D.toInt()),
        SportsTeam(1, "Falcons", "ATL", 0xFFA71930.toInt()),
        SportsTeam(19, "Giants", "NYG", 0xFF003C7F.toInt()),
        SportsTeam(30, "Jaguars", "JAX", 0xFF007487.toInt()),
        SportsTeam(20, "Jets", "NYJ", 0xFF115740.toInt()),
        SportsTeam(8, "Lions", "DET", 0xFF0076B6.toInt()),
        SportsTeam(9, "Packers", "GB", 0xFF204E32.toInt()),
        SportsTeam(29, "Panthers", "CAR", 0xFF0085CA.toInt()),
        SportsTeam(17, "Patriots", "NE", 0xFF002A5C.toInt()),
        SportsTeam(13, "Raiders", "LV", 0xFF000000.toInt()),
        SportsTeam(14, "Rams", "LAR", 0xFF003594.toInt()),
        SportsTeam(33, "Ravens", "BAL", 0xFF29126F.toInt()),
        SportsTeam(18, "Saints", "NO", 0xFFD3BC8D.toInt()),
        SportsTeam(26, "Seahawks", "SEA", 0xFF002A5C.toInt()),
        SportsTeam(23, "Steelers", "PIT", 0xFF000000.toInt()),
        SportsTeam(34, "Texans", "HOU", 0xFF021018.toInt()),
        SportsTeam(10, "Titans", "TEN", 0xFF4495D2.toInt()),
        SportsTeam(16, "Vikings", "MIN", 0xFF4F2683.toInt()),
    )
        private set

    private val lastCheck = mutableMapOf<Boolean, Long>()

    fun refresh(football: Boolean) {
        val now = System.currentTimeMillis()
        synchronized(lastCheck) {
            if (now - (lastCheck[football] ?: 0L) in 0 until 86_400_000L) return
            lastCheck[football] = now
        }
        val url = if (football) "https://site.api.espn.com/apis/site/v2/sports/football/nfl/teams"
            else "https://statsapi.mlb.com/api/v1/teams?sportId=1&activeStatus=Y"
        val updated = WidgetData.get(url)?.let { parse(it, football) }
        if (updated == null) synchronized(lastCheck) { lastCheck.remove(football) }
        else if (football) nfl = updated else mlb = updated
    }

    internal fun parse(raw: String, football: Boolean): List<SportsTeam>? = runCatching {
        val root = org.json.JSONObject(raw)
        val teams = if (football) root.getJSONArray("sports").getJSONObject(0)
            .getJSONArray("leagues").getJSONObject(0).getJSONArray("teams") else root.getJSONArray("teams")
        val known = (if (football) nfl else mlb).associateBy { it.id }
        val roster = (0 until teams.length()).map { i ->
            val row = teams.getJSONObject(i)
            val team = if (football) row.getJSONObject("team") else row
            val id = team.getInt("id")
            val name = team.getString(if (football) "name" else "teamName")
            val abbr = team.getString("abbreviation")
            require(id > 0 && name.isNotBlank() && abbr.matches(Regex("[A-Z0-9]{2,5}")))
            val color = team.optString("color").toIntOrNull(16)?.or(0xFF000000.toInt())
                ?: known[id]?.color ?: 0xFF243954.toInt()
            SportsTeam(id, name, abbr, color)
        }
        require(roster.map { it.id }.toSet().containsAll(known.keys))
        roster.distinctBy { it.id }.sortedBy { it.name }
    }.getOrNull()
}
