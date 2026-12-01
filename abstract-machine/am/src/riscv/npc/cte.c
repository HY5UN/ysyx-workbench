#include <am.h>
#include <riscv/riscv.h>
#include <klib.h>

static Context *(*user_handler)(Event, Context *) = NULL;

#define INTR 0x80000000

Context *__am_irq_handle(Context *c)
{
  if (user_handler)
  {
    Event ev = {0};
    uintptr_t ecode = c->mcause & ~INTR;
    ev.cause = ecode;
    switch (ecode)
    {
    case 11: // ecall
      if (c->GPR1 == (uintptr_t)-1)
        ev.event = EVENT_YIELD;
      else
        ev.event = EVENT_SYSCALL;
      c->mepc += 4;
      break;
    default:
      ev.event = EVENT_ERROR;
      break;
    }

    c = user_handler(ev, c);
    assert(c != NULL);
  }
  // printf("context size: %d\n", sizeof(Context));

  return c;
}

extern void __am_asm_trap(void);

bool cte_init(Context *(*handler)(Event, Context *))
{
  // initialize exception entry
  asm volatile("csrw mtvec, %0" : : "r"(__am_asm_trap));

  // register event handler
  user_handler = handler;

  return true;
}

Context *kcontext(Area kstack, void (*entry)(void *), void *arg)
{
  Context *cp = kstack.end - sizeof(Context);
  cp->mepc = (uintptr_t)entry;

  cp->gpr[10] = (uintptr_t)arg;

  return cp;
}

void yield()
{
#ifdef __riscv_e
  asm volatile("li a5, -1; ecall");
#else
  asm volatile("li a7, -1; ecall");
#endif
}

bool ienabled()
{
  return false;
}

void iset(bool enable)
{
}
