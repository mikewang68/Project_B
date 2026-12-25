package com.bdemo.iam.security.mapper;

import java.time.Instant;
import org.apache.ibatis.annotations.*;

@Mapper
public interface SessionMapper {
  @Insert("INSERT INTO iam.iam_session(id,user_id,expires_at) VALUES(#{id},#{user},#{expires})")
  void insert(
      @Param("id") String id, @Param("user") String user, @Param("expires") Instant expires);

  @Select(
      "SELECT COUNT(*) FROM iam.iam_session WHERE id=#{id} AND user_id=#{user} AND revoked_at IS"
          + " NULL AND expires_at>CURRENT_TIMESTAMP")
  int active(@Param("id") String id, @Param("user") String user);

  @Update(
      "UPDATE iam.iam_session SET revoked_at=CURRENT_TIMESTAMP,scope_selection_json=NULL WHERE user_id=#{user} AND revoked_at"
          + " IS NULL")
  void revokeUser(String user);

  /**
   * 锁定并返回当前尚未撤销的会话 id 列表（含已过期待清理项）。
   *
   * <p>openGauss 官方 JDBC 驱动（{@code opengauss-jdbc}）不支持在 {@code executeQuery} 上执行带
   * {@code UPDATE ... RETURNING} 的语句（在整合库 bpoc_integrated_v10 实测抛出“传回预期之外的结果”）。
   * 因此拆为两步：先 {@code FOR UPDATE} 锁定未撤销会话行，再执行 UPDATE，配合调用方 {@code @Transactional}
   * 保持与原先单条 UPDATE...RETURNING 相同的原子性和并发安全语义，同时兼容 PostgreSQL 与 openGauss 双引擎。
   */
  @Select("SELECT id FROM iam.iam_session WHERE user_id=#{user} AND revoked_at IS NULL FOR UPDATE")
  java.util.List<String> selectActiveIdsForRevoke(@Param("user") String user);

  @Update("UPDATE iam.iam_session SET revoked_at=CURRENT_TIMESTAMP,scope_selection_json=NULL"
      + " WHERE user_id=#{user} AND revoked_at IS NULL")
  int revokeAllActiveForUser(@Param("user") String user);

  /**
   * 返回本次注销原子撤销的会话 id 列表（在调用方 @Transactional 内先锁后更新）。
   * 保留同名接口方法以兼容既有调用与测试桩，同时避免在 openGauss 驱动上使用 executeQuery 执行 UPDATE...RETURNING。
   */
  default java.util.List<String> revokeUserAndReturnIds(String user) {
    java.util.List<String> ids = selectActiveIdsForRevoke(user);
    if (ids == null || ids.isEmpty()) {
      return java.util.List.of();
    }
    revokeAllActiveForUser(user);
    return ids;
  }

  @Select("SELECT id FROM iam.iam_session WHERE id=#{id} AND user_id=#{user} AND revoked_at IS NULL FOR UPDATE")
  java.util.List<String> selectActiveSessionForRevoke(@Param("id") String id, @Param("user") String user);

  @Update("UPDATE iam.iam_session SET revoked_at=CURRENT_TIMESTAMP,scope_selection_json=NULL"
      + " WHERE id=#{id} AND user_id=#{user} AND revoked_at IS NULL")
  int revokeSingleSession(@Param("id") String id, @Param("user") String user);

  /**
   * 仅原子撤销当前指定的单个会话（session.single=false 允许同账号多端登录时，退本机不踢其他端）。
   * 遵循 openGauss 兼容的两步锁定+更新模式，不使用 UPDATE...RETURNING，并绑定 user_id 防止跨主体越权撤销。
   */
  default java.util.List<String> revokeSessionAndReturnIds(String id, String user) {
    if (id == null || id.isBlank() || user == null || user.isBlank()) {
      return java.util.List.of();
    }
    java.util.List<String> ids = selectActiveSessionForRevoke(id, user);
    if (ids == null || ids.isEmpty()) {
      return java.util.List.of();
    }
    revokeSingleSession(id, user);
    return ids;
  }
}
