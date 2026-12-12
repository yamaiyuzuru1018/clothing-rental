package demo;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class RentalApplication {
    private static final BigDecimal MAX_BALANCE = new BigDecimal("9999999999.99");
    private static final Map<String, List<String>> CATALOG = Map.of(
        "categories", List.of("name"),
        "clothes", List.of("category_id", "title", "size_label", "daily_price", "description"),
        "photographers", List.of("name", "specialty", "description")
    );
    private final JdbcTemplate db;

    public RentalApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(RentalApplication.class, args); }

    @GetMapping("/{module}")
    public List<Map<String, Object>> list(@PathVariable String module, @RequestParam(required=false) Long profile) {
        return switch (module) {
            case "categories", "clothes", "photographers", "profiles" ->
                db.queryForList("SELECT * FROM " + module + " ORDER BY id DESC");
            case "rentals" -> db.queryForList("""
                SELECT r.*, c.title FROM rentals r JOIN clothes c ON c.id=r.clothes_id
                WHERE r.profile_id=? ORDER BY r.id DESC
                """, profile);
            case "appointments" -> db.queryForList("""
                SELECT a.*, p.name FROM appointments a JOIN photographers p ON p.id=a.photographer_id
                WHERE a.profile_id=? ORDER BY a.id DESC
                """, profile);
            case "wallet_entries" -> db.queryForList("SELECT * FROM wallet_entries WHERE profile_id=? ORDER BY id DESC", profile);
            case "reviews", "feedback" -> db.queryForList(
                "SELECT x.*, p.nickname FROM " + module + " x JOIN profiles p ON p.id=x.profile_id ORDER BY x.id DESC");
            default -> throw error(HttpStatus.NOT_FOUND, "模块不存在");
        };
    }

    @PostMapping("/{module}")
    @ResponseStatus(HttpStatus.CREATED)
    public void create(@PathVariable String module, @RequestBody Map<String, Object> input) {
        var columns = catalog(module);
        String marks = String.join(",", Collections.nCopies(columns.size(), "?"));
        db.update("INSERT INTO " + module + " (" + String.join(",", columns) + ") VALUES (" + marks + ")",
            values(columns, input).toArray());
    }

    @PutMapping("/{module}/{id}")
    public void edit(@PathVariable String module, @PathVariable long id, @RequestBody Map<String, Object> input) {
        var columns = catalog(module);
        var args = values(columns, input);
        args.add(id);
        String assignments = String.join(",", columns.stream().map(column -> column + "=?").toList());
        affected(db.update("UPDATE " + module + " SET " + assignments + " WHERE id=?", args.toArray()));
    }

    @DeleteMapping("/{module}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void remove(@PathVariable String module, @PathVariable long id) {
        catalog(module);
        affected(db.update("DELETE FROM " + module + " WHERE id=?", id));
    }

    record Profile(String nickname, String evidence) {}
    record ReviewDecision(Boolean approved, String opinion) {}
    record Rental(long profileId, long clothesId, String startOn, String endOn) {}
    record Appointment(long profileId, long photographerId, String shootOn, String notes) {}
    record Amount(String amount) {}
    record Review(long profileId, String kind, long targetId, int rating, String content) {}
    record Feedback(long profileId, String content) {}
    record Reply(String reply) {}

    @PostMapping("/profiles")
    @ResponseStatus(HttpStatus.CREATED)
    public void certify(@RequestBody Profile input) {
        db.update("INSERT INTO profiles (nickname,evidence) VALUES (?,?)",
            required(input.nickname(), "昵称", 80), required(input.evidence(), "认证说明", 500));
    }

    @PutMapping("/profiles/{id}")
    public void reapply(@PathVariable long id, @RequestBody Profile input) {
        if (db.update("UPDATE profiles SET evidence=?,opinion=NULL,status='PENDING' WHERE id=? AND status='REJECTED'",
            required(input.evidence(), "认证说明", 500), id) == 0) conflict("仅驳回的认证可以重新提交");
    }

    @PostMapping("/profiles/{id}/decision")
    public void decide(@PathVariable long id, @RequestBody ReviewDecision input) {
        if (input.approved() == null) throw error(HttpStatus.BAD_REQUEST, "请选择审核结果");
        if (db.update("UPDATE profiles SET status=?,opinion=? WHERE id=? AND status='PENDING'",
            input.approved() ? "APPROVED" : "REJECTED", required(input.opinion(), "审核意见", 500), id) == 0) {
            conflict("认证不存在或已审核");
        }
    }

    @PostMapping("/profiles/{id}/wallet/{action}")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void wallet(@PathVariable long id, @PathVariable String action, @RequestBody Amount input) {
        Map<String, Object> profile = approved(id);
        BigDecimal amount = money(input.amount());
        BigDecimal balance = (BigDecimal) profile.get("balance");
        switch (action) {
            case "recharge" -> {
                if (balance.add(amount).compareTo(MAX_BALANCE) > 0) conflict("余额超过演示上限");
                ledger(id, "RECHARGE", amount);
            }
            case "withdraw" -> {
                if (balance.compareTo(amount) < 0) conflict("余额不足");
                ledger(id, "WITHDRAW", amount.negate());
            }
            default -> throw error(HttpStatus.NOT_FOUND, "钱包操作不存在");
        }
    }

    @PostMapping("/rentals")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void bookClothes(@RequestBody Rental input) {
        Map<String, Object> profile = approved(input.profileId());
        LocalDate start = date(input.startOn()), end = date(input.endOn());
        long days = ChronoUnit.DAYS.between(start, end) + 1;
        if (days <= 0 || days > 30) throw error(HttpStatus.BAD_REQUEST, "租赁日期顺序无效，租期须为 1 至 30 天");
        var item = found("SELECT daily_price FROM clothes WHERE id=? FOR UPDATE", input.clothesId(), "服装不存在");
        if (count("SELECT COUNT(*) FROM rentals WHERE clothes_id=? AND status='BOOKED' AND start_on<=? AND end_on>=?",
                  input.clothesId(), end, start) > 0) conflict("该服装在所选日期已有租赁");
        BigDecimal cost = ((BigDecimal) item.get("daily_price")).multiply(BigDecimal.valueOf(days));
        if (((BigDecimal) profile.get("balance")).compareTo(cost) < 0) conflict("余额不足，无法提交租赁");
        db.update("INSERT INTO rentals (profile_id,clothes_id,start_on,end_on,cost) VALUES (?,?,?,?,?)",
            input.profileId(), input.clothesId(), start, end, cost);
        ledger(input.profileId(), "RENTAL", cost.negate());
    }

    @PostMapping("/appointments")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public void bookPhoto(@RequestBody Appointment input) {
        approved(input.profileId());
        LocalDate date = date(input.shootOn());
        found("SELECT id FROM photographers WHERE id=? FOR UPDATE", input.photographerId(), "摄影师不存在");
        if (count("SELECT COUNT(*) FROM appointments WHERE photographer_id=? AND shoot_on=?", input.photographerId(), date) > 0) {
            conflict("该摄影师当天已有约拍");
        }
        db.update("INSERT INTO appointments (profile_id,photographer_id,shoot_on,notes) VALUES (?,?,?,?)",
            input.profileId(), input.photographerId(), date, required(input.notes(), "约拍说明", 500));
    }

    @PostMapping("/{kind}/{id}/complete")
    public void complete(@PathVariable String kind, @PathVariable long id, @RequestParam long profile) {
        String table = orderTable(kind);
        if (db.update("UPDATE " + table + " SET status='COMPLETED' WHERE id=? AND profile_id=? AND status='BOOKED'", id, profile) == 0) {
            conflict("订单不属于该用户、已结束或不存在");
        }
    }

    @PostMapping("/reviews")
    @ResponseStatus(HttpStatus.CREATED)
    public void review(@RequestBody Review input) {
        String table = orderTable(input.kind());
        if (input.rating() < 1 || input.rating() > 5) throw error(HttpStatus.BAD_REQUEST, "评分须为 1 至 5 星");
        if (count("SELECT COUNT(*) FROM " + table + " WHERE id=? AND profile_id=? AND status='COMPLETED'",
            input.targetId(), input.profileId()) == 0) conflict("只可评价自己的已完成订单");
        db.update("INSERT INTO reviews (profile_id,kind,target_id,rating,content) VALUES (?,?,?,?,?)",
            input.profileId(), table, input.targetId(), input.rating(), required(input.content(), "评论", 500));
    }

    @PostMapping("/feedback")
    @ResponseStatus(HttpStatus.CREATED)
    public void feedback(@RequestBody Feedback input) {
        db.update("INSERT INTO feedback (profile_id,content) VALUES (?,?)", input.profileId(), required(input.content(), "反馈", 500));
    }

    @PostMapping("/feedback/{id}/reply")
    public void reply(@PathVariable long id, @RequestBody Reply input) {
        affected(db.update("UPDATE feedback SET reply=? WHERE id=?", required(input.reply(), "回复", 500), id));
    }

    private Map<String, Object> approved(long id) {
        var profile = found("SELECT status,balance FROM profiles WHERE id=? FOR UPDATE", id, "用户不存在");
        if (!"APPROVED".equals(profile.get("status"))) throw error(HttpStatus.FORBIDDEN, "请先通过认证");
        return profile;
    }

    private void ledger(long id, String kind, BigDecimal amount) {
        db.update("UPDATE profiles SET balance=balance+? WHERE id=?", amount, id);
        db.update("INSERT INTO wallet_entries (profile_id,kind,amount) VALUES (?,?,?)", id, kind, amount);
    }

    private long count(String sql, Object... args) { return db.queryForObject(sql, Long.class, args); }

    private Map<String, Object> found(String sql, long id, String message) {
        var rows = db.queryForList(sql, id);
        if (rows.isEmpty()) throw error(HttpStatus.NOT_FOUND, message);
        return rows.get(0);
    }

    private String orderTable(String kind) {
        return switch (kind) {
            case "rentals", "appointments" -> kind;
            default -> throw error(HttpStatus.NOT_FOUND, "订单类型不存在");
        };
    }

    private List<String> catalog(String module) {
        var columns = CATALOG.get(module);
        if (columns == null) throw error(HttpStatus.NOT_FOUND, "目录不存在");
        return columns;
    }

    private ArrayList<Object> values(List<String> columns, Map<String, Object> input) {
        var args = new ArrayList<Object>();
        for (String field : columns) {
            Object value = input.get(field);
            args.add(switch (field) {
                case "daily_price" -> money(value);
                case "category_id" -> positiveId(value);
                case "description" -> required(value, "介绍", 1000);
                case "size_label" -> required(value, "尺码", 24);
                case "name" -> required(value, "名称", 120);
                default -> required(value, "标题或专长", 150);
            });
        }
        return args;
    }

    private long positiveId(Object value) {
        try {
            long id = Long.parseLong(String.valueOf(value));
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "请选择有效分类");
    }

    private LocalDate date(String value) {
        try {
            LocalDate date = LocalDate.parse(value == null ? "" : value);
            if (date.getYear() >= 1000 && date.getYear() <= 9999) return date;
        } catch (DateTimeParseException ignored) {}
        throw error(HttpStatus.BAD_REQUEST, "日期格式无效");
    }

    private BigDecimal money(Object value) {
        String text = String.valueOf(value);
        if (text.matches("[0-9]{1,10}(\\.[0-9]{1,2})?")) {
            BigDecimal amount = new BigDecimal(text);
            if (amount.signum() > 0) return amount;
        }
        throw error(HttpStatus.BAD_REQUEST, "金额须为正数且最多两位小数");
    }

    private String required(Object value, String label, int max) {
        if (value instanceof String text && !text.isBlank() && text.strip().length() <= max) return text.strip();
        throw error(HttpStatus.BAD_REQUEST, label + "长度应在 1 到 " + max + " 之间");
    }

    private void affected(int count) {
        if (count == 0) throw error(HttpStatus.NOT_FOUND, "记录不存在");
    }

    private ResponseStatusException error(HttpStatus status, String reason) { return new ResponseStatusException(status, reason); }
    private void conflict(String reason) { throw error(HttpStatus.CONFLICT, reason); }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> problem(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error", failure.getReason()));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflictData() { return Map.of("error", "名称或评论重复、关联记录不存在，或记录仍被引用"); }
}
