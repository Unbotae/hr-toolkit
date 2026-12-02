import { useState, type FormEvent } from "react";
import { centerApi } from "./centerClient";
import "./center.css";
export function Credentials({
  setup = false,
  csrf = "",
  username = "",
  onSaved,
}: {
  setup?: boolean;
  csrf?: string;
  username?: string;
  onSaved: () => void;
}) {
  const [busy, setBusy] = useState(false),
    [error, setError] = useState("");
  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (busy) return;
    const values = new FormData(event.currentTarget);
    const field = (key: string) => String(values.get(key) ?? "");
    setError("");
    if (
      field("password") !== field("confirmation") ||
      field("secondaryPassword") !== field("secondaryConfirmation")
    ) {
      setError("两次填写的密码不一致");
      return;
    }
    const name = field("username").trim(),
      password = field("password"),
      secondaryPassword = field("secondaryPassword");
    if (!setup && name === username && !password && !secondaryPassword) {
      setError("请先填写需要修改的项目");
      return;
    }
    if (!setup && secondaryPassword && !field("currentSecondaryPassword")) {
      setError("修改二级密码需要输入当前二级密码");
      return;
    }
    setBusy(true);
    try {
      if (setup)
        await centerApi.setup({
          code: field("code").trim(),
          username: name,
          password,
          secondaryPassword,
        });
      else
        await centerApi.account(
          {
            currentPassword: field("currentPassword"),
            ...(name !== username ? { username: name } : {}),
            ...(password ? { password } : {}),
            ...(secondaryPassword
              ? {
                  secondaryPassword,
                  currentSecondaryPassword: field("currentSecondaryPassword"),
                }
              : {}),
          },
          csrf,
        );
      onSaved();
    } catch (e) {
      setError(e instanceof Error ? e.message : "保存失败");
    } finally {
      setBusy(false);
    }
  };
  const secret = (
    name: string,
    label: string,
    required: boolean,
    newSecret: boolean,
  ) => (
    <label>
      {label}
      <input
        name={name}
        type="password"
        minLength={newSecret ? 8 : undefined}
        maxLength={128}
        autoComplete={newSecret ? "new-password" : "current-password"}
        required={required}
      />
    </label>
  );
  return (
    <main className={"center-credentials" + (setup ? " is-setup" : "")}>
      <form onSubmit={submit} className="center-form">
        <h1>{setup ? "设置主控管理员" : "总控设置"}</h1>
        {setup ? (
          <label>
            设置码
            <input
              name="code"
              required
              autoComplete="off"
              placeholder="主控启动时显示的设置码"
            />
          </label>
        ) : (
          secret("currentPassword", "当前登录密码", true, false)
        )}
        <label>
          用户名
          <input
            name="username"
            required
            maxLength={64}
            defaultValue={username}
            autoComplete="username"
          />
        </label>
        {secret("password", setup ? "登录密码" : "新登录密码", setup, true)}
        {secret("confirmation", "确认登录密码", setup, true)}
        {!setup &&
          secret("currentSecondaryPassword", "当前二级密码", false, false)}
        {secret(
          "secondaryPassword",
          setup ? "二级密码" : "新二级密码",
          setup,
          true,
        )}
        {secret("secondaryConfirmation", "确认二级密码", setup, true)}
        {error && <p role="alert">{error}</p>}
        <button className="center-primary" disabled={busy}>
          {busy ? "正在保存" : setup ? "设置管理员" : "保存并重新登录"}
        </button>
      </form>
    </main>
  );
}
