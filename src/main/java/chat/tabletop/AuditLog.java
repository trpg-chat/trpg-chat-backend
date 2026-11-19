package chat.tabletop;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
class AuditLog {
    private final Database db;

    AuditLog(Database db) {
        this.db = db;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void record(long actor, String action, String targetType, long targetId, String targetName, String reason) {
        db.update("""
                INSERT INTO audit_log(actor_id,action,target_type,target_id,target_name,reason) VALUES (?,?,?,?,?,?)
                """, actor, action, targetType, targetId, targetName, reason);
    }

    void recordLimitedAdminLogin(String email, String reason) {
        db.update("""
                INSERT INTO audit_log(actor_id,action,target_type,target_id,target_name,reason)
                SELECT id,'ADMIN_LOGIN_LIMITED','USER',id,name,?
                FROM users WHERE email=? AND platform_admin
                """, reason, email);
    }
}
