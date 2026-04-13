Installation

```shell
    "repositories": [
    {
        "type": "path",
        "url": "app/Native/CameraFocus",
        "options": { "symlink": true }
    }
    ]
```
###Composer installation
```shell
composer update phpthinky/camera-focus
```

Sample laravel react integration
```shell
import { useState, useRef, useEffect, useCallback } from 'react';
import { BridgeCall, On, Off } from '#nativephp';

// Raw event class strings from nativephp.json.
// Do NOT use Events.Camera.* — the Events object only contains built-in NativePHP
// events; custom plugin events are not automatically added to it, so
// Events.Camera.PermissionGranted would be undefined at runtime.
const EV_GRANTED   = 'Native\\Mobile\\Events\\Camera\\PermissionGranted';
const EV_DENIED    = 'Native\\Mobile\\Events\\Camera\\PermissionDenied';
const EV_MEDIA_SEL = 'Native\\Mobile\\Events\\Gallery\\MediaSelected';
import { extractColorFromPath } from '../utils/camera';

/**
 * CameraCapture — in-WebView camera with CSS circle/box overlay.
 *
 * Flow (native device — CameraFocus plugin):
 *   1. User taps button → BridgeCall('Camera.GetPhoto') sent to Kotlin.
 *   2. Kotlin (CameraCoordinator) requests the Android/iOS camera runtime
 *      permission from the OS — NO CameraX activity is launched.
 *   3. On grant → fires Native\Mobile\Events\Camera\PermissionGranted.
 *   4. JS receives the event → opens getUserMedia (rear camera) inside the
 *      existing WebView — the page never navigates away.
 *   5. A CSS circle or box overlay (box-shadow curtain) guides sample placement.
 *   6. User taps the shutter → canvas grabs the video frame, averages the
 *      centre region, and calls onColorCaptured({ hex, r, g, b }).
 *
 * Flow (desktop browser / BridgeCall unavailable):
 *   BridgeCall rejects → component falls back to getUserMedia directly
 *   (permission granted by browser). Same camera UI appears.
 *
 * Props
 *   onColorCaptured({ hex, r, g, b })  called after successful extraction
 *   disabled        bool
 *   label           string  e.g. "Capture 1"
 *   captureNumber   1 | 2 | 3
 *   isDone          bool — show redo icon instead of camera icon
 *   overlayShape    'circle' (default) | 'box'
 *   overlaySize     number — indicator diameter as % of vmin (default 60)
 */
export default function CameraCapture({
    onColorCaptured,
    disabled,
    label,
    captureNumber,
    isDone,
    overlayShape = 'circle',
    overlaySize  = 40,
}) {
    const [isOpen,   setIsOpen]   = useState(false);
    const [ready,    setReady]    = useState(false);   // video is playing
    const [loading,  setLoading]  = useState(false);   // waiting for permission or capture
    const [error,    setError]    = useState(null);

    const videoRef        = useRef(null);
    const streamRef       = useRef(null);
    const fileRef         = useRef(null);
    const pendingRef      = useRef(false);   // true while camera BridgeCall is in-flight
    const galleryPending  = useRef(false);   // true while gallery BridgeCall is in-flight

    const callbackRef = useRef(onColorCaptured);
    useEffect(() => { callbackRef.current = onColorCaptured; }, [onColorCaptured]);

    // ── NativePHP event listeners ─────────────────────────────────────────────

    useEffect(() => {
        const handleGranted = () => {
            if (!pendingRef.current) return;
            pendingRef.current = false;
            openStream();
        };

        const handleDenied = () => {
            if (!pendingRef.current) return;
            pendingRef.current = false;
            setLoading(false);
            setError('Camera permission denied — use the gallery button instead.');
        };

        const handleMediaSelected = (payload) => {
            if (!galleryPending.current) return;
            galleryPending.current = false;
            setLoading(false);

            if (!payload?.success || !payload?.files?.length) return; // cancelled

            const src = payload.files[0].base64 ?? payload.files[0].fileUri;
            if (!src) { setError('No image data received from gallery.'); return; }

            setLoading(true);
            extractColorFromPath(src)
                .then(color => {
                    stopStream();
                    setIsOpen(false);
                    callbackRef.current(color);
                })
                .catch(() => setError('Could not extract colour from image.'))
                .finally(() => setLoading(false));
        };

        On(EV_GRANTED,   handleGranted);
        On(EV_DENIED,    handleDenied);
        On(EV_MEDIA_SEL, handleMediaSelected);

        return () => {
            Off(EV_GRANTED,   handleGranted);
            Off(EV_DENIED,    handleDenied);
            Off(EV_MEDIA_SEL, handleMediaSelected);
        };
    }, []); // eslint-disable-line react-hooks/exhaustive-deps

    // ── Stream lifecycle ──────────────────────────────────────────────────────

    const stopStream = useCallback(() => {
        streamRef.current?.getTracks().forEach(t => t.stop());
        streamRef.current = null;
        if (videoRef.current) videoRef.current.srcObject = null;
        setReady(false);
    }, []);

    // Called either from the PermissionGranted event handler or directly in
    // the fallback path when BridgeCall is not available.
    const openStream = useCallback(async () => {
        setError(null);
        setReady(false);
        try {
            const stream = await navigator.mediaDevices.getUserMedia({
                video: {
                    facingMode: { ideal: 'environment' },
                    width:      { ideal: 1280 },
                    height:     { ideal: 720 },
                },
                audio: false,
            });
            streamRef.current = stream;
            // Set isOpen BEFORE touching videoRef — the <video> element lives
            // inside {isOpen && ...} so videoRef.current is null until after the
            // re-render. srcObject is attached by the useEffect below.
            setIsOpen(true);
            setLoading(false);
        } catch (err) {
            setLoading(false);
            const denied = err.name === 'NotAllowedError' || err.name === 'PermissionDeniedError';
            setError(denied
                ? 'Camera permission denied — use the gallery button instead.'
                : 'Could not start camera: ' + err.message
            );
        }
    }, []);

    // When isOpen becomes true: attach stream to <video> (element just entered DOM).
    // When isOpen becomes false: stop the stream tracks.
    useEffect(() => {
        if (isOpen) {
            if (videoRef.current && streamRef.current) {
                videoRef.current.srcObject = streamRef.current;
            }
        } else {
            stopStream();
        }
    }, [isOpen, stopStream]);

    // Clean up on unmount
    useEffect(() => stopStream, [stopStream]);

    // ── Trigger ───────────────────────────────────────────────────────────────

    const handleOpen = async () => {
        if (pendingRef.current || loading) return;
        setError(null);
        setLoading(true);
        pendingRef.current = true;

        try {
            // Ask Kotlin to request the Android/iOS camera runtime permission.
            // When the OS dialog resolves, Kotlin fires PermissionGranted or
            // PermissionDenied (handled above by the NativePHP event listeners).
            await BridgeCall('Camera.GetPhoto', {
                id:          `capture-${captureNumber}`,
                regionShape: overlayShape,
                regionSize:  overlaySize,
            });
            // BridgeCall returned — waiting for the PermissionGranted event now.
        } catch {
            // BridgeCall not available (desktop browser or dev mode).
            // Fall through directly to getUserMedia.
            pendingRef.current = false;
            openStream();
        }
    };

    // ── Capture ───────────────────────────────────────────────────────────────

    const handleCapture = () => {
        const video = videoRef.current;
        if (!video || video.readyState < 2 || !ready) return;

        setLoading(true);
        setError(null);

        try {
            const vw = video.videoWidth;
            const vh = video.videoHeight;

            // Cap canvas to 300×300 to avoid OOM on high-res sensors
            const MAX   = 300;
            const scale = Math.min(1, MAX / vw, MAX / vh);
            const cw    = Math.max(1, Math.round(vw * scale));
            const ch    = Math.max(1, Math.round(vh * scale));

            const canvas = document.createElement('canvas');
            canvas.width = cw; canvas.height = ch;
            const ctx = canvas.getContext('2d');
            ctx.drawImage(video, 0, 0, cw, ch);

            // The CSS overlay is `overlaySize` vmin × `overlaySize` vmin, centred.
            // Mirror that proportion onto the canvas to sample the exact same region.
            const shorter  = Math.min(cw, ch);
            const regionPx = Math.max(1, Math.round(shorter * (overlaySize / 100)));
            const rx       = Math.floor((cw - regionPx) / 2);
            const ry       = Math.floor((ch - regionPx) / 2);

            const { data } = ctx.getImageData(rx, ry, regionPx, regionPx);
            const pixels   = regionPx * regionPx;

            let rSum = 0, gSum = 0, bSum = 0;
            for (let i = 0; i < data.length; i += 4) {
                rSum += data[i]; gSum += data[i + 1]; bSum += data[i + 2];
            }
            const r   = Math.round(rSum / pixels);
            const g   = Math.round(gSum / pixels);
            const b   = Math.round(bSum / pixels);
            const hex = '#' + [r, g, b]
                .map(v => v.toString(16).padStart(2, '0').toUpperCase())
                .join('');

            stopStream();
            setIsOpen(false);
            callbackRef.current({ hex, r, g, b });
        } catch {
            setError('Colour extraction failed — try again.');
        } finally {
            setLoading(false);
        }
    };

    // ── Gallery picker ────────────────────────────────────────────────────────

    const handleGallery = async () => {
        if (galleryPending.current || loading) return;
        setError(null);
        setLoading(true);
        galleryPending.current = true;

        try {
            await BridgeCall('Camera.PickMedia', {
                mediaType:      'image',
                multiple:       false,
                includeBase64:  true,
            });
            // Waiting for MediaSelected event
        } catch {
            // BridgeCall unavailable (browser/dev) — fall back to file input
            galleryPending.current = false;
            setLoading(false);
            fileRef.current?.click();
        }
    };

    // ── File-picker fallback (browser only) ───────────────────────────────────

    const handleFileChange = async (e) => {
        const file = e.target.files?.[0];
        if (!file) return;
        setLoading(true);
        setError(null);
        try {
            const url   = URL.createObjectURL(file);
            const color = await extractColorFromPath(url);
            URL.revokeObjectURL(url);
            stopStream();
            setIsOpen(false);
            callbackRef.current(color);
        } catch {
            setError('Could not extract colour from image.');
        } finally {
            setLoading(false);
            e.target.value = '';
        }
    };

    // ── Render ────────────────────────────────────────────────────────────────

    const isDisabled = disabled || loading;

    return (
        <>
            {/* Hidden file picker (gallery fallback) */}
            <input
                ref={fileRef}
                type="file"
                accept="image/*"
                className="hidden"
                onChange={handleFileChange}
            />

            {/* Trigger button */}
            <div className="flex flex-col items-center gap-1">
                <button
                    onClick={handleOpen}
                    disabled={isDisabled}
                    className={`flex items-center gap-2 px-4 py-2.5 rounded-xl text-sm font-medium transition-colors ${
                        isDone
                            ? 'bg-gray-100 text-gray-600 active:bg-gray-200'
                            : 'bg-green-700 text-white active:bg-green-800'
                    } disabled:opacity-40`}
                >
                    {loading ? (
                        <span className="w-4 h-4 border-2 border-current border-t-transparent rounded-full animate-spin" />
                    ) : isDone ? (
                        <RedoIcon />
                    ) : (
                        <CameraIcon />
                    )}
                    {loading ? 'Opening camera…' : label}
                </button>

                {error && !isOpen && (
                    <p className="text-xs text-red-500 text-center max-w-xs">{error}</p>
                )}
            </div>

            {/* ── Full-screen in-WebView camera ────────────────────────────────── */}
            {isOpen && (
                <div style={{
                    position: 'fixed', inset: 0, zIndex: 9999,
                    background: '#000',
                    display: 'flex', flexDirection: 'column',
                }}>
                    {/* Live video + CSS overlay */}
                    <div style={{ position: 'relative', flex: 1, overflow: 'hidden' }}>
                        <video
                            ref={videoRef}
                            autoPlay
                            playsInline
                            muted
                            onCanPlay={() => setReady(true)}
                            style={{ width: '100%', height: '100%', objectFit: 'cover', display: 'block' }}
                        />

                        {/*
                         * CSS overlay — a centred transparent circle or box.
                         * box-shadow spreads a dark vignette everywhere OUTSIDE the
                         * shape, creating the "cut-out" effect with zero canvas/SVG.
                         */}
                        <div style={{
                            position: 'absolute', inset: 0,
                            display: 'flex', alignItems: 'center', justifyContent: 'center',
                            pointerEvents: 'none',
                        }}>
                            <div style={{
                                width:        `${overlaySize}vmin`,
                                height:       `${overlaySize}vmin`,
                                border:       '2px solid rgba(255,255,255,0.9)',
                                borderRadius: overlayShape === 'circle' ? '50%' : '10px',
                                boxShadow:    '0 0 0 9999px rgba(0,0,0,0.50)',
                            }} />
                        </div>

                        {/* Instruction */}
                        <p style={{
                            position: 'absolute', bottom: '24%',
                            left: 0, right: 0, textAlign: 'center',
                            color: 'rgba(255,255,255,0.80)',
                            fontSize: '0.7rem', letterSpacing: '0.07em',
                            textTransform: 'uppercase', pointerEvents: 'none',
                        }}>
                            Align soil sample inside the {overlayShape}
                        </p>

                        {/* Error banner */}
                        {error && (
                            <div style={{
                                position: 'absolute', top: 16, left: 16, right: 16,
                                background: 'rgba(185,28,28,0.92)', color: '#fff',
                                borderRadius: 8, padding: '8px 14px',
                                fontSize: '0.78rem', textAlign: 'center',
                            }}>
                                {error}
                            </div>
                        )}
                    </div>

                    {/* Bottom controls: [close]  [shutter]  [gallery] */}
                    <div style={{
                        padding: '20px 40px 36px', background: '#0a0a0a',
                        display: 'flex', alignItems: 'center', justifyContent: 'space-between',
                    }}>
                        {/* Close */}
                        <IconButton
                            onClick={() => { stopStream(); setIsOpen(false); setError(null); }}
                            aria-label="Close camera"
                        >
                            <svg width="20" height="20" viewBox="0 0 24 24" fill="none"
                                stroke="currentColor" strokeWidth={2.5}
                                strokeLinecap="round" strokeLinejoin="round">
                                <path d="M6 18L18 6M6 6l12 12" />
                            </svg>
                        </IconButton>

                        {/* Shutter */}
                        <button
                            onClick={handleCapture}
                            disabled={!ready || loading}
                            aria-label="Capture"
                            style={{
                                width: 68, height: 68, borderRadius: '50%',
                                background: ready && !loading ? '#fff' : 'rgba(255,255,255,0.25)',
                                border: '4px solid rgba(255,255,255,0.30)',
                                display: 'flex', alignItems: 'center', justifyContent: 'center',
                                cursor: ready && !loading ? 'pointer' : 'default',
                                transition: 'background 0.2s',
                            }}
                        >
                            {loading && (
                                <span className="w-6 h-6 border-[3px] border-gray-400 border-t-transparent rounded-full animate-spin" />
                            )}
                        </button>

                        {/* Gallery picker — native PickMedia on device, file input in browser */}
                        <IconButton
                            onClick={handleGallery}
                            aria-label="Pick from gallery"
                        >
                            <svg width="20" height="20" viewBox="0 0 24 24" fill="none"
                                stroke="currentColor" strokeWidth={2}
                                strokeLinecap="round" strokeLinejoin="round">
                                <rect x="3" y="3" width="18" height="18" rx="2" ry="2" />
                                <circle cx="8.5" cy="8.5" r="1.5" />
                                <path d="M21 15l-5-5L5 21" />
                            </svg>
                        </IconButton>
                    </div>
                </div>
            )}
        </>
    );
}

// ── Small helpers ─────────────────────────────────────────────────────────────

function IconButton({ onClick, children, ...props }) {
    return (
        <button onClick={onClick} {...props} style={{
            width: 44, height: 44, borderRadius: '50%',
            background: 'rgba(255,255,255,0.12)',
            border: 'none', color: '#fff',
            display: 'flex', alignItems: 'center', justifyContent: 'center',
            cursor: 'pointer',
        }}>
            {children}
        </button>
    );
}

function CameraIcon() {
    return (
        <svg xmlns="http://www.w3.org/2000/svg" className="w-4 h-4" fill="none"
            viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
            <path strokeLinecap="round" strokeLinejoin="round"
                d="M3 9a2 2 0 012-2h.93a2 2 0 001.664-.89l.812-1.22A2 2 0 0110.07 4h3.86a2 2 0 011.664.89l.812 1.22A2 2 0 0018.07 7H19a2 2 0 012 2v9a2 2 0 01-2 2H5a2 2 0 01-2-2V9z" />
            <path strokeLinecap="round" strokeLinejoin="round" d="M15 13a3 3 0 11-6 0 3 3 0 016 0z" />
        </svg>
    );
}

function RedoIcon() {
    return (
        <svg xmlns="http://www.w3.org/2000/svg" className="w-4 h-4" fill="none"
            viewBox="0 0 24 24" stroke="currentColor" strokeWidth={2}>
            <path strokeLinecap="round" strokeLinejoin="round"
                d="M4 4v5h.582m15.356 2A8.001 8.001 0 004.582 9m0 0H9m11 11v-5h-.581m0 0a8.003 8.003 0 01-15.357-2m15.357 2H15" />
        </svg>
    );
}
```