package com.bdemo.iam.user.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/** 用户。JSON 字段与前端 iam/types.ts 的 User 保持一致。 */
public class User {

  private java.util.Map<String, Object> fabricIdentity;

  public java.util.Map<String, Object> getFabricIdentity() {
    return fabricIdentity;
  }

  public void setFabricIdentity(java.util.Map<String, Object> value) {
    fabricIdentity = value;
  }

  private String id;
  private String username;
  private String name;
  private String phone;
  private String email;
  @JsonIgnore private String password;
  private List<String> roleIds = new ArrayList<>();
  private String zone;
  private String company;
  private String dept;
  private String group;
  @JsonIgnore private String zoneCode;
  @JsonIgnore private String companyCode;
  @JsonIgnore private String deptCode;
  @JsonIgnore private String groupCode;
  private List<String> orgCodes = new ArrayList<>();
  private String orgPath;
  private String status = "active";
  private String blockchainId;
  private String blockchainAddress;
  private String employeeNo;
  private String jobType;
  private String workArea;
  private String qualificationNo;
  private String qualificationExpireAt;
  private String dutyStatus;
  private Boolean dispatchable;
  private String mobileDeviceId;
  private LocalDateTime lastLoginAt;
  private LocalDateTime createdAt;
  private LocalDateTime updatedAt;

  public String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public String getUsername() {
    return username;
  }

  public void setUsername(String username) {
    this.username = username;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public String getPhone() {
    return phone;
  }

  public void setPhone(String phone) {
    this.phone = phone;
  }

  public String getEmail() {
    return email;
  }

  public void setEmail(String email) {
    this.email = email;
  }

  public String getPassword() {
    return password;
  }

  public void setPassword(String password) {
    this.password = password;
  }

  public List<String> getRoleIds() {
    return roleIds;
  }

  public void setRoleIds(List<String> roleIds) {
    this.roleIds = roleIds == null ? new ArrayList<>() : roleIds;
  }

  public String getZone() {
    return zone;
  }

  public void setZone(String zone) {
    this.zone = zone;
  }

  public String getCompany() {
    return company;
  }

  public void setCompany(String company) {
    this.company = company;
  }

  public String getDept() {
    return dept;
  }

  public void setDept(String dept) {
    this.dept = dept;
  }

  public String getGroup() {
    return group;
  }

  public void setGroup(String group) {
    this.group = group;
  }

  public String getZoneCode() {
    return zoneCode;
  }

  public void setZoneCode(String zoneCode) {
    this.zoneCode = zoneCode;
  }

  public String getCompanyCode() {
    return companyCode;
  }

  public void setCompanyCode(String companyCode) {
    this.companyCode = companyCode;
  }

  public String getDeptCode() {
    return deptCode;
  }

  public void setDeptCode(String deptCode) {
    this.deptCode = deptCode;
  }

  public String getGroupCode() {
    return groupCode;
  }

  public void setGroupCode(String groupCode) {
    this.groupCode = groupCode;
  }

  public List<String> getOrgCodes() {
    return orgCodes;
  }

  public void setOrgCodes(List<String> orgCodes) {
    this.orgCodes = orgCodes == null ? new ArrayList<>() : orgCodes;
  }

  public String getOrgPath() {
    return orgPath;
  }

  public void setOrgPath(String orgPath) {
    this.orgPath = orgPath;
  }

  public String getStatus() {
    return status;
  }

  public void setStatus(String status) {
    this.status = status;
  }

  public String getBlockchainId() {
    return blockchainId;
  }

  public void setBlockchainId(String blockchainId) {
    this.blockchainId = blockchainId;
  }

  public String getBlockchainAddress() {
    return blockchainAddress;
  }

  public void setBlockchainAddress(String blockchainAddress) {
    this.blockchainAddress = blockchainAddress;
  }

  public String getEmployeeNo() { return employeeNo; }
  public void setEmployeeNo(String employeeNo) { this.employeeNo = employeeNo; }
  public String getJobType() { return jobType; }
  public void setJobType(String jobType) { this.jobType = jobType; }
  public String getWorkArea() { return workArea; }
  public void setWorkArea(String workArea) { this.workArea = workArea; }
  public String getQualificationNo() { return qualificationNo; }
  public void setQualificationNo(String qualificationNo) { this.qualificationNo = qualificationNo; }
  public String getQualificationExpireAt() { return qualificationExpireAt; }
  public void setQualificationExpireAt(String qualificationExpireAt) { this.qualificationExpireAt = qualificationExpireAt; }
  public String getDutyStatus() { return dutyStatus; }
  public void setDutyStatus(String dutyStatus) { this.dutyStatus = dutyStatus; }
  public Boolean getDispatchable() { return dispatchable; }
  public void setDispatchable(Boolean dispatchable) { this.dispatchable = dispatchable; }
  public String getMobileDeviceId() { return mobileDeviceId; }
  public void setMobileDeviceId(String mobileDeviceId) { this.mobileDeviceId = mobileDeviceId; }

  public LocalDateTime getLastLoginAt() {
    return lastLoginAt;
  }

  public void setLastLoginAt(LocalDateTime lastLoginAt) {
    this.lastLoginAt = lastLoginAt;
  }

  public LocalDateTime getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(LocalDateTime createdAt) {
    this.createdAt = createdAt;
  }

  public LocalDateTime getUpdatedAt() {
    return updatedAt;
  }

  public void setUpdatedAt(LocalDateTime updatedAt) {
    this.updatedAt = updatedAt;
  }
}
