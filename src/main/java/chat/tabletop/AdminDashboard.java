package chat.tabletop;

import java.sql.Date;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Service
class AdminDashboard {
    private static final ZoneId TIME_ZONE = ZoneId.of("Asia/Shanghai");

    // A sent message remains part of historical activity after it is soft-deleted.
    private static final String MESSAGES_IN_WINDOW = """
            SELECT created_at,author_id,channel_id FROM messages WHERE created_at>=? AND created_at<?
            UNION ALL
            SELECT created_at,author_id,channel_id FROM campaign_side_messages WHERE created_at>=? AND created_at<?
            """;
    private static final String DAILY_ACTIVITY = """
            SELECT (sent.created_at AT TIME ZONE ?)::date AS day,
                   count(DISTINCT sent.author_id) AS speakers,count(*) AS messages
            FROM (%s) sent
            GROUP BY 1
            """.formatted(MESSAGES_IN_WINDOW);
    private static final String SUMMARY = """
            SELECT count(*) AS accounts,
                   count(*) FILTER (WHERE created_at>=? AND created_at<?) AS new_accounts,
                   (SELECT count(DISTINCT c.server_id) FROM (%s) sent
                    JOIN channels c ON c.id=sent.channel_id) AS active_servers,
                   (SELECT count(*) FROM campaign_sessions cs JOIN channels c ON c.id=cs.channel_id
                    JOIN servers s ON s.id=c.server_id
                    WHERE cs.started AND NOT c.archived AND NOT s.disabled) AS running_campaigns,
                   (SELECT count(*) FROM reports WHERE status='OPEN') AS open_reports
            FROM users
            """.formatted(MESSAGES_IN_WINDOW);

    private final Database db;

    AdminDashboard(Database db) {
        this.db = db;
    }

    record Day(LocalDate date, long speakers, long messages) {}
    record Today(LocalDate date, long speakers, long messages, long newAccounts, long activeServers) {}
    record Totals(long accounts, long runningCampaigns, long openReports) {}
    record Overview(OffsetDateTime asOf, String timezone, Today today, Totals totals, List<Day> series) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    Overview overview(int days) {
        if (days != 7 && days != 30) throw ApiException.invalid("请选择近 7 天或近 30 天");

        OffsetDateTime asOf = OffsetDateTime.now(ZoneOffset.UTC);
        LocalDate today = asOf.atZoneSameInstant(TIME_ZONE).toLocalDate();
        LocalDate firstDay = today.minusDays(days - 1);
        OffsetDateTime start = firstDay.atStartOfDay(TIME_ZONE).toOffsetDateTime();
        OffsetDateTime startOfToday = today.atStartOfDay(TIME_ZONE).toOffsetDateTime();

        var byDay = new HashMap<LocalDate, Day>();
        for (var row : db.rows(DAILY_ACTIVITY, TIME_ZONE.getId(), start, asOf, start, asOf)) {
            var date = ((Date) row.get("day")).toLocalDate();
            byDay.put(date, new Day(date, (long) row.get("speakers"), (long) row.get("messages")));
        }
        List<Day> series = firstDay.datesUntil(today.plusDays(1))
                .map(date -> byDay.getOrDefault(date, new Day(date, 0, 0)))
                .toList();
        var summary = db.one(SUMMARY, startOfToday, asOf, startOfToday, asOf, startOfToday, asOf);
        Day lastDay = series.getLast();
        return new Overview(asOf, TIME_ZONE.getId(),
                new Today(today, lastDay.speakers(), lastDay.messages(),
                        (long) summary.get("newAccounts"), (long) summary.get("activeServers")),
                new Totals((long) summary.get("accounts"), (long) summary.get("runningCampaigns"),
                        (long) summary.get("openReports")),
                series);
    }
}

@RestController
@PlatformAdmin
@RequestMapping("/api/admin/dashboard")
class AdminDashboardController {
    private final AdminDashboard dashboard;

    AdminDashboardController(AdminDashboard dashboard) {
        this.dashboard = dashboard;
    }

    @GetMapping
    AdminDashboard.Overview overview(@RequestParam(defaultValue = "7") int days) {
        return dashboard.overview(days);
    }
}
