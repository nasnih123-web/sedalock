import { useState } from 'react';
import type { JSX } from 'react';
import { Button, Glass, Input } from 'glisse';
import { KeyRound, Mail } from 'lucide-react';
import {
  confirmPasswordReset,
  requestPasswordReset,
  type ApiError,
} from '../api/client';

/**
 * Forgot-password screen (Persian, RTL).
 *
 * Step 1: the user enters their email and requests a reset link.
 * Step 2: the user enters the code from the email plus a new password.
 * The server always answers step 1 with the same generic message,
 * whether or not the account exists.
 *
 * This screen is NOT wired into App.tsx / OnboardingWizard yet -- the
 * coordinator wires it in after the parallel worker finishes (see the
 * wiring snippet in the task report). Props:
 * - initialToken: pre-fill the code, e.g. from a reset deep link.
 * - onBack: return to the login screen.
 * - onDone: called after a successful reset (go back to login).
 */

type Step = 'request' | 'confirm' | 'done';

function errorMessageFa(error: unknown): string {
  if (typeof error === 'object' && error !== null && 'message_fa' in error) {
    const messageFa = (error as ApiError).message_fa;
    if (typeof messageFa === 'string' && messageFa.length > 0) {
      return messageFa;
    }
  }
  if (error instanceof Error && error.message.length > 0) {
    return error.message;
  }
  return 'خطایی رخ داد؛ دوباره تلاش کنید.';
}

export interface ForgotPasswordProps {
  initialToken?: string;
  onBack: () => void;
  onDone: () => void;
}

export function ForgotPassword({ initialToken, onBack, onDone }: ForgotPasswordProps): JSX.Element {
  const [step, setStep] = useState<Step>(initialToken ? 'confirm' : 'request');
  const [email, setEmail] = useState('');
  const [token, setToken] = useState(initialToken ?? '');
  const [newPassword, setNewPassword] = useState('');
  const [newPasswordRepeat, setNewPasswordRepeat] = useState('');
  const [notice, setNotice] = useState('');
  const [errorFa, setErrorFa] = useState('');
  const [busy, setBusy] = useState(false);

  async function handleRequest(): Promise<void> {
    setErrorFa('');
    setNotice('');
    if (!email.includes('@')) {
      setErrorFa('ایمیل معتبر وارد کنید.');
      return;
    }
    setBusy(true);
    try {
      const result = await requestPasswordReset({ phone_or_email: email.trim() });
      setNotice(result.message);
      setStep('confirm');
    } catch (error) {
      setErrorFa(errorMessageFa(error));
    } finally {
      setBusy(false);
    }
  }

  async function handleConfirm(): Promise<void> {
    setErrorFa('');
    if (token.trim().length === 0) {
      setErrorFa('کد ارسال‌شده به ایمیل را وارد کنید.');
      return;
    }
    if (newPassword.length < 8) {
      setErrorFa('رمز عبور جدید باید حداقل ۸ کاراکتر باشد.');
      return;
    }
    if (newPassword !== newPasswordRepeat) {
      setErrorFa('تکرار رمز عبور با رمز عبور جدید یکسان نیست.');
      return;
    }
    setBusy(true);
    try {
      await confirmPasswordReset({ token: token.trim(), new_password: newPassword });
      setStep('done');
    } catch (error) {
      setErrorFa(errorMessageFa(error));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="flex min-h-full flex-col items-center justify-center px-4 py-8">
      <Glass variant="regular" className="w-full max-w-md" style={{ borderRadius: 24, padding: 24 }}>
        <div className="flex flex-col gap-4">
          {step === 'request' && (
            <>
              <h1 className="text-center text-xl font-bold">فراموشی رمز عبور</h1>
              <p>
                ایمیل حساب خود را وارد کنید؛ اگر حسابی با این ایمیل وجود داشته باشد، لینک بازنشانی
                رمز عبور برای شما ارسال می‌شود.
              </p>
              <Input
                aria-label="ایمیل"
                icon={<Mail />}
                clearable
                value={email}
                onValueChange={setEmail}
                placeholder="ایمیل"
              />
              {errorFa !== '' && <p>{errorFa}</p>}
              <Button variant="filled" size="lg" loading={busy} onClick={() => void handleRequest()}>
                ارسال لینک بازنشانی
              </Button>
              <Button size="lg" onClick={onBack}>
                بازگشت به ورود
              </Button>
            </>
          )}

          {step === 'confirm' && (
            <>
              <h1 className="text-center text-xl font-bold">بازنشانی رمز عبور</h1>
              {notice !== '' && <p>{notice}</p>}
              <p>کد ارسال‌شده به ایمیل را وارد کنید و رمز عبور جدید را انتخاب کنید.</p>
              <Input
                aria-label="کد بازنشانی"
                icon={<KeyRound />}
                clearable
                value={token}
                onValueChange={setToken}
                placeholder="کد بازنشانی"
                style={{ direction: 'ltr', textAlign: 'left' }}
              />
              <Input
                aria-label="رمز عبور جدید"
                icon={<KeyRound />}
                type="password"
                value={newPassword}
                onValueChange={setNewPassword}
                placeholder="رمز عبور جدید (حداقل ۸ کاراکتر)"
              />
              <Input
                aria-label="تکرار رمز عبور جدید"
                icon={<KeyRound />}
                type="password"
                value={newPasswordRepeat}
                onValueChange={setNewPasswordRepeat}
                placeholder="تکرار رمز عبور جدید"
              />
              {errorFa !== '' && <p>{errorFa}</p>}
              <Button variant="filled" size="lg" loading={busy} onClick={() => void handleConfirm()}>
                تغییر رمز عبور
              </Button>
              <Button size="lg" onClick={() => setStep('request')}>
                ارسال دوبارهٔ لینک
              </Button>
              <Button size="lg" onClick={onBack}>
                بازگشت به ورود
              </Button>
            </>
          )}

          {step === 'done' && (
            <>
              <h1 className="text-center text-xl font-bold">رمز عبور تغییر کرد</h1>
              <p>رمز عبور شما با موفقیت تغییر کرد. همهٔ نشست‌های قبلی بسته شد؛ با رمز عبور جدید وارد شوید.</p>
              <Button variant="filled" size="lg" onClick={onDone}>
                بازگشت به ورود
              </Button>
            </>
          )}
        </div>
      </Glass>
    </div>
  );
}
