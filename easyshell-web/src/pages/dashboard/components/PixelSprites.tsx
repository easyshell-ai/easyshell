import type { BossMood, BottleneckKind, EmployeeAppearance, EmployeeMood, SupervisorMood } from '../officeModel';

const HAIR_COLORS = ['#3b2f2f', '#5c4033', '#27272a', '#6b4423', '#4a3728', '#1f2937'];
const SHIRT_COLORS = [
  'var(--studio-shirt-0)',
  'var(--studio-shirt-1)',
  'var(--studio-shirt-2)',
  'var(--studio-shirt-3)',
  'var(--studio-shirt-4)',
];

/** Executive Boss scene in the Boss Office — mood driven 100% by real telemetry. */
export function BossSceneSprite({ mood }: { mood: BossMood }) {
  const screenTone =
    mood === 'alert' ? 'var(--office-hot)' : mood === 'focused' ? 'var(--office-warm)' : mood === 'empty' ? 'var(--office-muted)' : 'var(--office-cool)';

  return (
    <svg
      className="px-sprite px-boss-sprite"
      data-mood={mood}
      viewBox="0 0 112 84"
      shapeRendering="crispEdges"
      aria-hidden="true"
    >
      {/* Rug under executive desk */}
      <rect x="6" y="54" width="100" height="24" rx="2" fill="var(--studio-rug)" />
      <rect x="10" y="58" width="92" height="16" fill="none" stroke="var(--office-line)" strokeWidth="1" strokeDasharray="2 2" />

      {/* Potted pixel plant (left) */}
      <g className="px-plant">
        <rect x="10" y="44" width="10" height="10" fill="var(--office-primary)" opacity="0.85" />
        <rect x="9" y="42" width="12" height="3" fill="var(--office-primary)" />
        <rect x="14" y="34" width="2" height="8" fill="var(--office-cool)" />
        <rect x="10" y="30" width="6" height="6" fill="var(--office-cool)" opacity="0.9" />
        <rect x="15" y="28" width="6" height="6" fill="var(--office-cool)" />
        <rect x="12" y="24" width="6" height="5" fill="var(--office-cool)" opacity="0.8" />
      </g>

      {/* Cozy office cat napping on corner cushion when relaxed */}
      {mood === 'relaxed' && (
        <g className="px-cat">
          <rect x="88" y="64" width="16" height="7" fill="var(--studio-desk-edge)" />
          <rect x="90" y="61" width="10" height="5" fill="var(--office-warm)" />
          <rect x="98" y="59" width="5" height="5" fill="var(--office-warm)" />
          <rect x="98" y="57" width="2" height="2" fill="var(--office-warm)" />
          <rect x="101" y="57" width="2" height="2" fill="var(--office-warm)" />
          <rect x="100" y="61" width="2" height="1" fill="var(--studio-outline)" />
        </g>
      )}

      {/* Executive leather chair back */}
      <rect x="44" y="16" width="24" height="24" fill="var(--studio-chair)" />
      <rect x="46" y="14" width="20" height="4" fill="var(--studio-chair)" />
      <rect x="46" y="18" width="20" height="20" fill="var(--studio-chair-hi)" opacity="0.35" />

      {/* Boss character */}
      <g className={mood === 'alert' ? 'px-boss-alert' : mood === 'focused' ? 'px-boss-focus' : 'px-boss-calm'}>
        {/* Hair */}
        <rect x="49" y="16" width="14" height="5" fill="#2d2622" />
        <rect x="48" y="18" width="16" height="3" fill="#2d2622" />
        {/* Head */}
        <rect x="50" y="20" width="12" height="10" fill="var(--studio-skin)" />
        {/* Eyes / Glasses */}
        {mood === 'focused' ? (
          <>
            <rect x="51" y="23" width="4" height="3" fill="var(--studio-outline)" />
            <rect x="57" y="23" width="4" height="3" fill="var(--studio-outline)" />
            <rect x="52" y="24" width="2" height="1" fill="var(--office-info)" />
            <rect x="58" y="24" width="2" height="1" fill="var(--office-info)" />
            <rect x="55" y="24" width="2" height="1" fill="var(--studio-outline)" />
          </>
        ) : (
          <>
            <rect x="52" y="24" width="2" height="2" fill="var(--studio-outline)" />
            <rect x="58" y="24" width="2" height="2" fill="var(--studio-outline)" />
          </>
        )}
        {/* Mouth */}
        {mood === 'alert' ? (
          <rect x="55" y="28" width="3" height="2" fill="var(--office-hot)" />
        ) : (
          <rect x="54" y="28" width="4" height="1" fill="var(--studio-outline)" opacity="0.6" />
        )}
        {/* Suit & Accent Tie */}
        <rect x="46" y="30" width="20" height="14" fill="var(--studio-boss-suit)" />
        <rect x="54" y="30" width="4" height="6" fill="var(--office-paper)" />
        <rect x="55" y="31" width="2" height="10" fill="var(--office-primary)" />

        {/* Mood-specific hand prop */}
        {mood === 'relaxed' && (
          <g>
            {/* Coffee mug */}
            <rect x="65" y="36" width="6" height="6" fill="var(--office-paper)" />
            <rect x="71" y="37" width="2" height="3" fill="var(--office-paper)" />
            <rect x="66" y="37" width="4" height="2" fill="#6b4423" />
            <g className="px-steam">
              <rect x="66" y="31" width="1" height="3" fill="var(--office-muted)" opacity="0.7" />
              <rect x="69" y="29" width="1" height="4" fill="var(--office-muted)" opacity="0.55" />
            </g>
          </g>
        )}
        {mood === 'alert' && (
          <g>
            {/* Handset near ear */}
            <rect x="44" y="22" width="4" height="9" fill="var(--office-hot)" />
            <rect x="46" y="22" width="2" height="2" fill="var(--office-hot)" />
            <rect x="46" y="29" width="2" height="2" fill="var(--office-hot)" />
          </g>
        )}
      </g>

      {/* Executive desk */}
      <rect x="24" y="42" width="66" height="18" fill="var(--studio-desk-top)" />
      <rect x="24" y="58" width="66" height="6" fill="var(--studio-desk-edge)" />
      <rect x="26" y="44" width="62" height="2" fill="var(--studio-desk-hi)" opacity="0.45" />

      {/* Dual executive monitors */}
      <rect x="28" y="32" width="16" height="12" fill="var(--studio-outline)" />
      <rect x="30" y="34" width="12" height="8" fill={screenTone} opacity="0.28" />
      <rect x="31" y="36" width="8" height="1" fill={screenTone} />
      <rect x="31" y="39" width="5" height="1" fill={screenTone} opacity="0.7" />
      <rect x="34" y="44" width="4" height="2" fill="var(--studio-outline)" />

      <rect x="70" y="32" width="16" height="12" fill="var(--studio-outline)" />
      <rect x="72" y="34" width="12" height="8" fill={screenTone} opacity="0.28" />
      <rect x="73" y="39" width="2" height="2" fill={screenTone} />
      <rect x="76" y="37" width="2" height="4" fill={screenTone} />
      <rect x="79" y="35" width="2" height="6" fill={screenTone} />
      <rect x="76" y="44" width="4" height="2" fill="var(--studio-outline)" />

      {/* Desk beacon / lamp */}
      {mood === 'alert' ? (
        <g className="px-beacon">
          <rect x="54" y="46" width="6" height="3" fill="var(--studio-outline)" />
          <rect x="55" y="42" width="4" height="4" fill="var(--office-hot)" />
        </g>
      ) : mood === 'empty' ? (
        <g>
          <rect x="47" y="45" width="18" height="7" fill="var(--office-primary)" opacity="0.2" stroke="var(--office-primary)" strokeWidth="1" />
          <rect x="50" y="48" width="12" height="1" fill="var(--office-primary)" />
        </g>
      ) : (
        <g>
          <rect x="50" y="46" width="12" height="5" fill="var(--office-paper)" opacity="0.85" />
          <rect x="52" y="48" width="8" height="1" fill="var(--office-muted)" opacity="0.6" />
        </g>
      )}
    </svg>
  );
}

/** Walking / Standing Department Supervisor sprite (32x36). */
export function SupervisorWalkSprite({ mood, walking }: { mood: SupervisorMood; walking: boolean }) {
  const badgeColor =
    mood === 'alert' ? 'var(--office-hot)' : mood === 'busy' ? 'var(--office-warm)' : mood === 'unconfirmed' ? 'var(--office-info)' : 'var(--office-cool)';

  return (
    <svg
      className={`px-sprite px-supervisor-sprite${walking ? ' is-walking' : ''}`}
      data-mood={mood}
      viewBox="0 0 32 36"
      shapeRendering="crispEdges"
      aria-hidden="true"
    >
      {/* Ground shadow */}
      <rect x="9" y="32" width="14" height="3" fill="var(--studio-shadow)" opacity="0.28" />

      <g className="px-walk-body">
        {/* Alert / Question floating icon above head */}
        {mood === 'alert' && (
          <g className="px-bob-alert">
            <rect x="14" y="0" width="4" height="6" fill="var(--office-hot)" />
            <rect x="15" y="1" width="2" height="2" fill="#ffffff" />
            <rect x="15" y="4" width="2" height="1" fill="#ffffff" />
          </g>
        )}
        {mood === 'unconfirmed' && (
          <g>
            <rect x="13" y="0" width="6" height="6" fill="var(--office-info)" />
            <rect x="15" y="1" width="2" height="2" fill="#ffffff" />
            <rect x="15" y="4" width="2" height="1" fill="#ffffff" />
          </g>
        )}

        {/* Hair & Supervisor Headset */}
        <rect x="11" y="7" width="10" height="4" fill="#322823" />
        <rect x="10" y="9" width="12" height="3" fill="#322823" />
        {/* Head */}
        <rect x="11" y="11" width="10" height="7" fill="var(--studio-skin)" />
        {/* Eyes (facing right by default; CSS flip mirrors when walking left) */}
        <rect x="14" y="13" width="2" height="2" fill="var(--studio-outline)" />
        <rect x="18" y="13" width="2" height="2" fill="var(--studio-outline)" />
        {/* Headset mic */}
        <rect x="10" y="12" width="2" height="4" fill="var(--office-primary)" />
        <rect x="12" y="16" width="3" height="1" fill="var(--office-primary)" />

        {/* Blazer + Tie */}
        <rect x="9" y="18" width="14" height="9" fill="var(--studio-supervisor-suit)" />
        <rect x="15" y="18" width="3" height="8" fill="var(--office-paper)" />
        <rect x="16" y="19" width="1" height="6" fill={badgeColor} />

        {/* Prop in front hand: Clipboard (patrol), Flag (alert), Teacup (empty) */}
        {mood === 'empty' ? (
          <g>
            <rect x="22" y="21" width="5" height="4" fill="var(--office-paper)" />
            <rect x="23" y="22" width="3" height="1" fill="var(--office-cool)" />
          </g>
        ) : mood === 'alert' ? (
          <g>
            <rect x="23" y="13" width="1" height="13" fill="var(--studio-outline)" />
            <rect x="24" y="13" width="6" height="5" fill="var(--office-hot)" />
          </g>
        ) : (
          <g>
            <rect x="22" y="19" width="6" height="7" fill="var(--studio-desk-top)" />
            <rect x="23" y="20" width="4" height="5" fill="var(--office-paper)" />
            <rect x="24" y="21" width="2" height="1" fill={badgeColor} />
            <rect x="24" y="23" width="2" height="1" fill="var(--office-muted)" />
          </g>
        )}
      </g>

      {/* Walking legs */}
      <rect className="px-leg-l" x="11" y="27" width="4" height="6" fill="var(--studio-outline)" />
      <rect className="px-leg-r" x="17" y="27" width="4" height="6" fill="var(--studio-outline)" />
    </svg>
  );
}

/** Mini 2.5D Employee Workstation scene — every posture & screen reflects real telemetry. */
export function EmployeeDeskSprite({
  mood,
  appearance,
  bottleneck,
  hasActiveTask,
  osBadge,
}: {
  mood: EmployeeMood;
  appearance: EmployeeAppearance;
  bottleneck: BottleneckKind;
  hasActiveTask: boolean;
  osBadge: string;
}) {
  const hair = HAIR_COLORS[appearance.hairStyle];
  const shirt = SHIRT_COLORS[appearance.shirtVariant];
  const screenColor =
    mood === 'overheated'
      ? 'var(--office-hot)'
      : mood === 'busy' || mood === 'unstable'
        ? 'var(--office-warm)'
        : mood === 'relaxed'
          ? 'var(--office-cool)'
          : 'var(--office-muted)';

  const isTyping = mood === 'relaxed' || mood === 'busy' || mood === 'overheated';

  return (
    <svg
      className="px-sprite px-employee-sprite"
      data-mood={mood}
      viewBox="0 0 96 60"
      shapeRendering="crispEdges"
      aria-hidden="true"
    >
      {/* Floor mat */}
      <rect x="8" y="42" width="80" height="14" rx="2" fill="var(--studio-mat)" />

      {/* Chair back */}
      <rect x="20" y="22" width="16" height="16" fill="var(--studio-chair)" />
      <rect x="22" y="20" width="12" height="3" fill="var(--studio-chair)" />

      {/* Employee (absent when offline!) */}
      {mood !== 'offline' ? (
        <g className={mood === 'overheated' ? 'px-emp-hot' : mood === 'busy' ? 'px-emp-busy' : mood === 'relaxed' ? 'px-emp-calm' : ''}>
          {/* Head */}
          <rect x="23" y="16" width="10" height="9" fill="var(--studio-skin)" />
          {/* Flush cheeks when overheated */}
          {mood === 'overheated' && (
            <>
              <rect x="24" y="21" width="2" height="2" fill="var(--office-hot)" opacity="0.55" />
              <rect x="30" y="21" width="2" height="2" fill="var(--office-hot)" opacity="0.55" />
            </>
          )}
          {/* Hairstyle variants */}
          <rect x="22" y="13" width="12" height="4" fill={hair} />
          {appearance.hairStyle === 1 && <rect x="25" y="10" width="6" height="3" fill={hair} />}
          {appearance.hairStyle === 2 && (
            <>
              <rect x="21" y="15" width="2" height="7" fill={hair} />
              <rect x="33" y="15" width="2" height="7" fill={hair} />
            </>
          )}
          {appearance.hairStyle === 3 && <rect x="21" y="12" width="14" height="3" fill={hair} />}
          {appearance.hairStyle === 4 && <rect x="23" y="11" width="8" height="2" fill={hair} />}
          {appearance.hairStyle === 5 && (
            <>
              <rect x="21" y="14" width="2" height="4" fill={hair} />
              <rect x="33" y="14" width="2" height="4" fill={hair} />
            </>
          )}

          {/* Accessories */}
          {appearance.accessory === 'cap' && (
            <>
              <rect x="22" y="11" width="12" height="4" fill="var(--office-primary)" />
              <rect x="28" y="13" width="8" height="2" fill="var(--office-primary)" />
            </>
          )}
          {appearance.accessory === 'headphones' && (
            <>
              <rect x="21" y="12" width="14" height="2" fill="var(--studio-outline)" />
              <rect x="20" y="15" width="3" height="5" fill="var(--office-info)" />
              <rect x="33" y="15" width="3" height="5" fill="var(--office-info)" />
            </>
          )}
          {appearance.accessory === 'glasses' ? (
            <>
              <rect x="25" y="19" width="3" height="2" fill="var(--studio-outline)" />
              <rect x="29" y="19" width="3" height="2" fill="var(--studio-outline)" />
              <rect x="28" y="19" width="1" height="1" fill="var(--studio-outline)" />
            </>
          ) : (
            <>
              <rect x="26" y="19" width="2" height="2" fill="var(--studio-outline)" />
              <rect x="30" y="19" width="2" height="2" fill="var(--studio-outline)" />
            </>
          )}

          {/* Torso */}
          <rect x="21" y="25" width="14" height="12" fill={shirt} />
          {/* Typing hands */}
          <rect
            className={isTyping ? (mood === 'relaxed' ? 'px-hand-slow' : 'px-hand-fast') : ''}
            x="33"
            y="30"
            width="6"
            height="3"
            fill="var(--studio-skin)"
          />

          {/* Overheated steam & sweat drops */}
          {mood === 'overheated' && (
            <g className="px-overheat">
              <rect x="19" y="11" width="2" height="4" fill="var(--office-info)" />
              <rect x="25" y="5" width="2" height="4" fill="var(--office-hot)" opacity="0.85" />
              <rect x="30" y="3" width="2" height="5" fill="var(--office-hot)" opacity="0.7" />
              <rect x="34" y="6" width="2" height="3" fill="var(--office-warm)" opacity="0.8" />
            </g>
          )}

          {/* Puzzled question bubble (stale / unknown) */}
          {mood === 'puzzled' && (
            <g>
              <rect x="36" y="4" width="12" height="10" rx="1" fill="var(--office-paper)" stroke="var(--office-line)" strokeWidth="1" />
              <rect x="40" y="6" width="4" height="1" fill="var(--office-muted)" />
              <rect x="43" y="7" width="1" height="2" fill="var(--office-muted)" />
              <rect x="41" y="9" width="2" height="1" fill="var(--office-muted)" />
              <rect x="41" y="11" width="2" height="1" fill="var(--office-muted)" />
            </g>
          )}

          {/* Unstable signal bars */}
          {mood === 'unstable' && (
            <g className="px-signal-blink">
              <rect x="38" y="11" width="2" height="3" fill="var(--office-warm)" />
              <rect x="42" y="9" width="2" height="5" fill="var(--office-warm)" opacity="0.55" />
              <rect x="46" y="6" width="2" height="8" fill="var(--office-line)" />
            </g>
          )}
        </g>
      ) : (
        /* Offline empty chair cushion */
        <rect x="22" y="31" width="12" height="6" fill="var(--studio-chair-hi)" opacity="0.45" />
      )}

      {/* Desk */}
      <rect x="36" y="34" width="48" height="12" fill="var(--studio-desk-top)" />
      <rect x="36" y="45" width="48" height="5" fill="var(--studio-desk-edge)" />
      <rect x="38" y="35" width="44" height="2" fill="var(--studio-desk-hi)" opacity="0.4" />
      {/* Keyboard */}
      <rect x="40" y="37" width="12" height="4" fill="var(--studio-outline)" opacity="0.7" />
      <rect x="41" y="38" width="10" height="2" fill="var(--office-line)" opacity="0.65" />

      {/* Monitor */}
      <rect x="55" y="16" width="24" height="18" fill="var(--studio-outline)" />
      <rect x="64" y="34" width="6" height="4" fill="var(--studio-outline)" />
      <rect x="61" y="37" width="12" height="2" fill="var(--studio-outline)" />
      {/* Monitor screen */}
      <rect
        x="57"
        y="18"
        width="20"
        height="14"
        fill={mood === 'offline' ? 'var(--studio-screen-off)' : screenColor}
        opacity={mood === 'offline' ? 1 : 0.24}
      />
      {mood === 'offline' ? (
        <>
          <rect x="64" y="24" width="6" height="2" fill="var(--office-muted)" opacity="0.45" />
          {/* OFF desk tent sign */}
          <rect x="42" y="28" width="11" height="7" fill="var(--office-paper)" stroke="var(--office-line)" strokeWidth="1" />
          <rect x="44" y="31" width="7" height="1" fill="var(--office-hot)" opacity="0.75" />
        </>
      ) : mood === 'puzzled' ? (
        <>
          <rect x="65" y="21" width="4" height="1" fill="var(--office-muted)" />
          <rect x="68" y="22" width="1" height="2" fill="var(--office-muted)" />
          <rect x="66" y="24" width="2" height="1" fill="var(--office-muted)" />
          <rect x="66" y="27" width="2" height="2" fill="var(--office-muted)" />
        </>
      ) : (
        <g className={mood === 'overheated' ? 'px-screen-pulse' : ''}>
          <rect x="59" y="20" width="11" height="2" fill={screenColor} />
          <rect x="59" y="24" width="15" height="2" fill={screenColor} opacity="0.8" />
          <rect x="59" y="28" width="8" height="2" fill={screenColor} opacity="0.6" />
        </g>
      )}

      {/* Coffee cup for relaxed online employee */}
      {mood === 'relaxed' && (
        <g>
          <rect x="78" y="36" width="5" height="5" fill="var(--office-paper)" />
          <rect x="79" y="37" width="3" height="1" fill="#6b4423" />
          <rect className="px-steam" x="80" y="32" width="1" height="3" fill="var(--office-muted)" opacity="0.55" />
        </g>
      )}

      {/* Bottleneck badge on top-right when overheated */}
      {mood === 'overheated' && bottleneck && (
        <g>
          <rect x="72" y="4" width="22" height="11" rx="2" fill="var(--office-hot)" />
          <text
            x="83"
            y="12"
            textAnchor="middle"
            fill="#ffffff"
            fontSize="6.5"
            fontFamily="var(--office-mono)"
            fontWeight="700"
          >
            {bottleneck.toUpperCase()}
          </text>
        </g>
      )}

      {/* Real running task badge */}
      {hasActiveTask && (
        <g className="px-task-badge">
          <rect x="56" y="4" width="14" height="10" rx="2" fill="var(--office-info)" />
          <polygon points="61,6 61,12 67,9" fill="#ffffff" />
        </g>
      )}

      {/* Tiny OS badge near desk corner */}
      <text
        x="84"
        y="55"
        textAnchor="end"
        fill="var(--office-faint)"
        fontSize="6"
        fontFamily="var(--office-mono)"
        fontWeight="600"
      >
        {osBadge}
      </text>
    </svg>
  );
}

/** Friendly reception desk icon for the ungrouped Open Desk Area (never fakes a cluster supervisor). */
export function ReceptionDeskSprite() {
  return (
    <svg className="px-sprite px-reception-sprite" viewBox="0 0 40 32" shapeRendering="crispEdges" aria-hidden="true">
      <rect x="4" y="18" width="32" height="10" fill="var(--studio-desk-top)" />
      <rect x="4" y="26" width="32" height="4" fill="var(--studio-desk-edge)" />
      <rect x="13" y="10" width="14" height="8" fill="var(--office-paper)" stroke="var(--office-line)" strokeWidth="1" />
      <rect x="16" y="13" width="8" height="2" fill="var(--office-primary)" opacity="0.8" />
      {/* Tiny welcome plant */}
      <rect x="6" y="13" width="4" height="5" fill="var(--office-primary)" opacity="0.7" />
      <rect x="5" y="9" width="6" height="4" fill="var(--office-cool)" />
    </svg>
  );
}

/** Small decorative pixel plant for room corners. */
export function OfficePlantSprite() {
  return (
    <svg className="px-sprite px-corner-plant" viewBox="0 0 18 22" shapeRendering="crispEdges" aria-hidden="true">
      <rect x="5" y="14" width="8" height="7" fill="var(--office-primary)" opacity="0.8" />
      <rect x="4" y="13" width="10" height="2" fill="var(--office-primary)" />
      <rect x="8" y="8" width="2" height="5" fill="var(--office-cool)" />
      <rect x="4" y="6" width="5" height="4" fill="var(--office-cool)" opacity="0.9" />
      <rect x="9" y="5" width="5" height="4" fill="var(--office-cool)" />
      <rect x="6" y="2" width="6" height="4" fill="var(--office-cool)" opacity="0.85" />
    </svg>
  );
}
