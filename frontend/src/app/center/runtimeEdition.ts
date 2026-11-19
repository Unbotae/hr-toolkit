import type { AccountFeature } from "../../pages/admin/contracts";

const regular: readonly AccountFeature[] = ["host.read", "metrics.read", "logs.read"];
const maintenance: readonly AccountFeature[] = [...regular, "db.debug", "db.relations", "db.update", "package.frontend",
  "package.war", "package.interface", "package.inject", "db.backup.mode", "db.backup.schedule", "db.backup.table",
  ...((import.meta.env.MODE === "maintenance" || import.meta.env.MODE === "test") ? ["db.backup.delete", "db.backup.download", "db.backup.export"] as const : []),
  "db.restore.table", "tomcat.control", "redis.flushdb"];

/** UI projection only. The server independently enforces the local startup edition. */
export function editionFeatures(edition: unknown): readonly AccountFeature[] {
  if (import.meta.env.MODE !== "regular" && edition === "MAINTENANCE") return maintenance;
  return edition === "REGULAR" || edition === undefined ? regular : [];
}
