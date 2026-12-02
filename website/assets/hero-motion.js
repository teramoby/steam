(() => {
  "use strict";
  const hero = document.querySelector(".hero");
  if (!hero) return;
  const canvas = document.createElement("canvas");
  const context = canvas.getContext("2d");
  if (!context) return;
  canvas.className = "hero-motion";
  canvas.setAttribute("aria-hidden", "true");
  hero.prepend(canvas);

  const reduced = matchMedia("(prefers-reduced-motion: reduce)");
  const pointer = matchMedia("(hover: hover) and (pointer: fine)");
  let width = 0;
  let height = 0;
  let frame = 0;
  let visible = true;
  let active = false;
  let targetX = 0;
  let targetY = 0;
  let currentX = 0;
  let currentY = 0;
  let strength = 0;
  let seed = 8128;
  const random = () => {
    seed = (seed * 16807) % 2147483647;
    return (seed - 1) / 2147483646;
  };
  const particles = Array.from({ length: 160 }, () => ({
    u: random(),
    v: random(),
    length: 0.9 + random() * 1.7,
    alpha: 0.07 + random() * 0.1,
    angle: random() * Math.PI,
    x: 0,
    y: 0,
  }));
  // The CSS media rules also stop motion immediately when preferences change.
  const interactive = () => getComputedStyle(canvas).display !== "none";
  const stop = () => {
    cancelAnimationFrame(frame);
    frame = 0;
  };
  const draw = () => {
    context.clearRect(0, 0, width, height);
    const glow = context.createRadialGradient(
      currentX,
      currentY,
      0,
      currentX,
      currentY,
      Math.min(width * 0.48, 440),
    );
    glow.addColorStop(0, "rgba(53,211,174,0.065)");
    glow.addColorStop(1, "rgba(53,211,174,0)");
    context.fillStyle = glow;
    context.fillRect(0, 0, width, height);
    let unsettled = false;
    for (const particle of particles) {
      const x = particle.u * width;
      const y = particle.v * height;
      const dx = x - currentX;
      const dy = y - currentY;
      const distance = Math.hypot(dx, dy);
      const influence =
        Math.exp(-(distance * distance) / (2 * 185 * 185)) * strength;
      const shiftX = (dx / Math.max(distance, 1)) * influence * 22;
      const shiftY = (dy / Math.max(distance, 1)) * influence * 22;
      particle.x += (shiftX - particle.x) * 0.12;
      particle.y += (shiftY - particle.y) * 0.12;
      unsettled ||=
        Math.abs(shiftX - particle.x) + Math.abs(shiftY - particle.y) > 0.04;
      const edge = Math.min(1, particle.v * 8, (1 - particle.v) * 8);
      const angle = particle.angle + influence * 0.5;
      context.strokeStyle = `rgba(91,223,192,${(particle.alpha + influence * 0.18) * edge})`;
      context.lineWidth = 1;
      context.lineCap = "round";
      context.beginPath();
      context.moveTo(x + particle.x, y + particle.y);
      context.lineTo(
        x + particle.x + Math.cos(angle) * particle.length,
        y + particle.y + Math.sin(angle) * particle.length,
      );
      context.stroke();
    }
    return unsettled;
  };
  const tick = () => {
    frame = 0;
    if (!interactive() || !visible || document.hidden) return;
    currentX += (targetX - currentX) * 0.075;
    currentY += (targetY - currentY) * 0.075;
    strength += ((active ? 1 : 0) - strength) * 0.08;
    const unsettled = draw();
    if (
      unsettled ||
      Math.abs(targetX - currentX) + Math.abs(targetY - currentY) > 0.1 ||
      Math.abs((active ? 1 : 0) - strength) > 0.002
    ) {
      frame = requestAnimationFrame(tick);
    }
  };
  const animate = () => {
    if (!frame && interactive() && visible && !document.hidden)
      frame = requestAnimationFrame(tick);
  };
  const reset = () => {
    stop();
    active = false;
    strength = 0;
    targetX = currentX = width * 0.65;
    targetY = currentY = height * 0.42;
    for (const particle of particles) particle.x = particle.y = 0;
    canvas.dataset.motion = interactive() ? "interactive" : "static";
    draw();
  };
  const resize = () => {
    const bounds = hero.getBoundingClientRect();
    width = bounds.width;
    height = bounds.height;
    const ratio = Math.min(devicePixelRatio || 1, 1.5);
    canvas.width = Math.round(width * ratio);
    canvas.height = Math.round(height * ratio);
    context.setTransform(ratio, 0, 0, ratio, 0, 0);
    reset();
  };
  hero.addEventListener(
    "pointermove",
    (event) => {
      if (!interactive() || event.pointerType === "touch") return;
      const bounds = hero.getBoundingClientRect();
      targetX = event.clientX - bounds.left;
      targetY = event.clientY - bounds.top;
      active = true;
      animate();
    },
    { passive: true },
  );
  hero.addEventListener(
    "pointerleave",
    () => {
      active = false;
      targetX = width * 0.65;
      targetY = height * 0.42;
      animate();
    },
    { passive: true },
  );
  reduced.addEventListener("change", reset);
  pointer.addEventListener("change", reset);
  document.addEventListener("visibilitychange", () =>
    document.hidden ? stop() : reset(),
  );
  new ResizeObserver(resize).observe(hero);
  new IntersectionObserver(([entry]) => {
    visible = entry.isIntersecting;
    if (!visible) stop();
  }).observe(hero);
  resize();
})();
