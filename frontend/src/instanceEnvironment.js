export const INSTANCE_ENVIRONMENTS = ["生产", "预发布", "测试", "开发"];
export const VENDOR_ENTERPRISE_ADAPTER = "dataease-enterprise-vendor-compose-v1";

export const rehearsalTarget = (item) => item?.environmentPurpose === "rehearsal" || item?.tag === "演练";

export function instanceEnvironment(instance) {
  if (INSTANCE_ENVIRONMENTS.includes(instance?.environment))
    return instance.environment;
  if (INSTANCE_ENVIRONMENTS.includes(instance?.tag)) return instance.tag;
  return "未设置";
}

export function applicationServices(instance) {
  return [VENDOR_ENTERPRISE_ADAPTER, "dataease-enterprise-compose-v1"].includes(instance?.deploymentAdapter)
    ? "DataEase 应用及配套服务"
    : "DataEase 应用";
}
