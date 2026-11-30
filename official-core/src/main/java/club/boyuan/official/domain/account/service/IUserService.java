package club.boyuan.official.domain.account.service;

import club.boyuan.official.common.dto.PageResultDTO;
import club.boyuan.official.domain.account.dto.UserDTO;
import club.boyuan.official.persistence.entity.User;
import club.boyuan.official.common.exception.BusinessException;
import com.baomidou.mybatisplus.spring.service.IService;
import org.springframework.data.domain.Pageable;

import java.util.List;
import java.util.Map;

public interface IUserService extends IService<User> {
    /*增加用户*/
    User add(UserDTO user);
    User getUserById(Integer userId);

    /**
     * 软删除用户（置 is_deleted=1）。
     * 不做物理删除：简历、面试安排、评价、结果都挂着 user_id，
     * 真删会留下一地孤儿行，历史数据也就此不可追溯。
     */
    void softDeleteUser(Integer userId);
    User edit(UserDTO user);
    void deleteUserById(Integer userId);
    List<User> getAllUsers(User currentUser);
    User getUserByUsername(String username);
    User getUserByEmail(String email);
    User getUserByPhone(String phone);
    User register(UserDTO userDTO);
    User updateUserStatus(Integer userId, String status);

    /**
     * 按条件分页查用户。
     * roleGroup 为 RBAC 分组：all/admin/member/nonmember/console（角色来源 user_role 关联，见 ADR-0001）；
     * 其中 console 按权限 console:access 判定「能进管理后台」，不枚举角色码；
     * keyword 匹配姓名/学号/邮箱/手机。
     */
    PageResultDTO<User> getUsersByConditions(String roleGroup, Integer roleId, String dept, String status, String keyword, Pageable pageable, User currentUser);

    /** 用户分类统计（total/frozen/adminCount/memberCount/nonMemberCount），全量、单条 SQL 聚合 */
    Map<String, Object> getUserStats();

    /**
     * 更新用户头像
     * @param userId 用户ID
     * @param avatarPath 头像路径
     * @return 更新后的用户实体
     */
    User updateAvatar(Integer userId, String avatarPath) throws BusinessException;
    User updatePassword(Integer userId, String newPassword);
    User updateUserMembership(Integer userId, Boolean isMember);

    /**
     * 批量更新用户状态
     * @param userIds 用户ID列表
     * @param status 状态值 (active 或 frozen)
     * @return 更新的用户数量
     */
    int batchUpdateUserStatus(List<Integer> userIds, String status);

    /**
     * 批量更新用户部门
     * @param userIds 用户ID列表
     * @param dept 部门名称
     * @return 更新的用户数量
     */
    int batchUpdateUserDept(List<Integer> userIds, String dept);

    int batchUpdateUserDeptById(List<Integer> userIds, Integer deptId);

    /**
     * 批量更新用户会员状态
     * @param userIds 用户ID列表
     * @param isMember 会员状态
     * @return 更新的用户数量
     */
    int batchUpdateUserMembership(List<Integer> userIds, Boolean isMember);
}