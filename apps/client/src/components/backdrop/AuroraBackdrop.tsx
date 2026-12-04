import './AuroraBackdrop.css';

export function AuroraBackdrop({ isSpeech }: { isSpeech: boolean }) {
  return (
    <div
      className={isSpeech ? 'aurora-backdrop aurora-backdrop--speech' : 'aurora-backdrop'}
      data-glisse-backdrop=""
      aria-hidden="true"
    />
  );
}
