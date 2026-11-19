import type { Plugin } from "vite";

const regularSources = [
  /^main-regular\.tsx$/,
  /^api\/(?:center|client|nodeHostEnvironment|nodeReads)\.ts$/,
  /^app\/(?:RegularRootApp\.tsx|app-shell\.css)$/,
  /^app\/center\/(?:CenterApp|CenterNodesPage|CenterShell|FirstLoginPage|NodeLogHistoryView|NodeLogsPanel|NodeMetricsPanel|NodeServerTabs|OperatorWorkspace|operatorNavigation|runtimeEdition|center|node-logs)\.[a-z]+$/,
  /^components\/(?:AccessDialog|TrendChart)\.tsx$/,
  /^pages\/(?:(?:HostEnvironmentPage|LoginPage|ServerStatusPage)\.tsx|(?:host-environment|login|server-status)\.css)$/,
  /^pages\/admin\/(?:AccountActionDialog|AccountForm|AccountGrantFields|AccountsPage|contracts|accounts)\.[a-z]+$/,
  /^styles\/(?:global|tokens)\.css$/,
  /^assets\/login\/[\w-]+\.(?:svg|png|ttf)$/,
];
const regularDependency = /(?:^|\/)(?:@remix-run\/router|lucide-react|react-dom|react-router-dom|react-router|react|scheduler)\//;
const excludedCode = /api\/(?:auth\/recovery|initialization|host\/environment|metrics(?:\?|\/refresh)|terminal|files|database|maintenance|security\/(?:unlock|lock))|\/database\/(?:backup|debug)|\/reference\/linux|\/server\/components|shell\.open|db\.backup\.(?:mode|schedule)|file\.browse/;

function isRegularSource(path: string) {
  return regularSources.some(pattern => pattern.test(path));
}

export function regularBuild(edition: "regular" | "maintenance" = "regular"): Plugin {
  let root: string;
  const isAllowedSource = (path: string) => isRegularSource(path) || edition === "maintenance"
    && /^(?:main-maintenance\.tsx|api\/maintenance(?:Relations|Backup|Attachment)\.ts|app\/center\/(?:Maintenance(?:Relations|Backup|Middleware|BatchPackage|Package|Sql)Page\.tsx|MaintenanceExportForm\.tsx|maintenance-(?:relations|backup|sql)\.css))$/.test(path);
  const excluded = edition === "regular" ? excludedCode : /api\/(?:auth\/recovery|initialization|host\/environment|metrics(?:\?|\/refresh)|terminal|files|database)|\/reference\/linux|\/server\/components|db\.terminal|shell\.open|file\.(?:browse|write)/;
  return {
    name: edition + "-build",
    configResolved(config) { root = config.root.replace(/\\/g, "/") + "/"; },
    transformIndexHtml: {
      order: "pre",
      handler: html => html.replace("/src/main.tsx", `/src/main-${edition}.tsx`),
    },
    generateBundle: {
      order: "post",
      handler(_options, bundle) {
        const files = Object.values(bundle).map(output => {
          if (output.type === "asset") {
            if (output.fileName.endsWith(".css") && /\.login-recovery|\.xterm/.test(String(output.source))) {
              this.error(`Unexpected recovery or terminal styles in ${edition} frontend asset: ${output.fileName}`);
            }
            const sources = Array.from(new Set(output.originalFileNames.map(source => {
              const normalized = source.replace(/\\/g, "/");
              return normalized.startsWith(root) ? normalized.slice(root.length) : normalized;
            }))).sort();
            for (const source of sources) {
              if (source !== "index.html" && !(source.startsWith("src/") && isAllowedSource(source.slice(4)))) {
                this.error(`Unexpected ${edition} frontend asset: ${source}`);
              }
            }
            return { file: output.fileName, sources };
          }

          const forbidden = output.code.match(excluded)?.[0];
          if (forbidden) this.error(`Unexpected code in ${edition} frontend bundle: ${forbidden}`);

          const modules = Object.entries(output.modules)
            .filter(([id, module]) => module.renderedLength > 0 || id.endsWith(".css"))
            .map(([id]) => {
              const normalized = id.replace(/\\/g, "/");
              if (normalized === "\0vite/modulepreload-polyfill.js" || normalized === "\0commonjsHelpers.js" ||
                  edition === "maintenance" && normalized === "\0vite/preload-helper.js") return normalized.slice(1);
              const dependency = normalized.slice(normalized.lastIndexOf("/node_modules/") + "/node_modules/".length);
              if (normalized.includes("/node_modules/") && regularDependency.test(dependency)) return "node_modules/" + dependency;
              const source = normalized.slice(normalized.lastIndexOf("/src/") + "/src/".length);
              if (normalized.includes("/src/") && isAllowedSource(source)) return "src/" + source;
              return this.error(`Unexpected ${edition} frontend module: ${id}`);
            }).sort();
          return { file: output.fileName, modules };
        });
        this.emitFile({ type: "asset", fileName: "bundle-inventory.json", source: JSON.stringify(files, null, 2) });
      },
    },
  };
}
