import { AudioLines, Lock, Settings, Shield } from 'lucide-react';
import { TabBar } from 'glisse';
import { useAppStore } from '../store/useAppStore';
import type { TabId } from '../store/useAppStore';

export function AppTabBar() {
  // R2 §2 — selectors, not a bare `useAppStore()`: the bar only cares
  // about the active tab, so theme / low-power / sheet writes must not
  // re-render it.
  const tab = useAppStore((state) => state.tab);
  const setTab = useAppStore((state) => state.setTab);

  return (
    <div
      style={{
        position: 'fixed',
        left: 16,
        right: 16,
        bottom: 'max(16px, env(safe-area-inset-bottom))',
        display: 'flex',
        justifyContent: 'center',
        pointerEvents: 'none',
      }}
    >
      <div style={{ pointerEvents: 'auto' }}>
        {/*
          Glisse positions its selection pill with physical left offsets
          (translateX(active * slot)), so in an RTL page the pill lands on
          the mirrored tab. The bar is therefore rendered LTR with the
          items reversed: the visual order is unchanged (right-to-left
          still reads guard, remote, voice, settings) and the library's
          LTR math lands the pill on the actually selected tab. Selection
          still matches by item.value, so behaviour is unaffected.
        */}
        <TabBar
          value={tab}
          onValueChange={(value) => setTab(value as TabId)}
          style={{ direction: 'ltr' }}
          items={[
            { value: 'settings', label: 'تنظیمات', icon: <Settings /> },
            { value: 'voice', label: 'اثر صدا', icon: <AudioLines /> },
            { value: 'remote', label: 'قفل از راه دور', icon: <Lock /> },
            { value: 'guard', label: 'نگهبان', icon: <Shield /> },
          ]}
        />
      </div>
    </div>
  );
}
